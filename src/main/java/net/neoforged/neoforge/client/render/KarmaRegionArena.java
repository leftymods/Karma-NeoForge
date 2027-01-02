package net.neoforged.neoforge.client.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import com.mojang.blaze3d.shaders.Uniform;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GL45;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Nvidium-inspired Region-Batched Geometry Arena (8x4x8 sections = 128x64x128 blocks per VBO).
 * Uses vanilla DefaultVertexFormat.BLOCK (32 B/vertex) and vanilla terrain shaders with zero
 * Mod API breakage (RenderLevelStageEvent, AddSectionGeometryEvent, and resource packs stay intact).
 *
 * - Tier 0 (GL 3.2+ / Intel UHD / macOS): glMultiDrawElementsBaseVertex (1 draw per visible region)
 * - Tier 1 (GL 4.3+): glMultiDrawElementsIndirect (1 indirect draw per visible region)
 * - Tier 2 (GL 4.5+ / ARB_buffer_storage): persistent-coherent mapped staging ring + DSA copy
 */
public final class KarmaRegionArena {
    private static final Logger LOGGER = LoggerFactory.getLogger("KarmaRegionArena");
    private static final int VERTEX_STRIDE = 32; // DefaultVertexFormat.BLOCK
    private static final int INITIAL_REGION_VERTICES = 16384; // 512 KiB per region VBO
    private static final int STAGING_SEG_BYTES = 1024 * 1024; // 1 MiB per segment
    private static final int STAGING_SEG_COUNT = 4;           // 4 MiB total persistent ring
    private static final int STAGING_RING_BYTES = STAGING_SEG_BYTES * STAGING_SEG_COUNT;
    private static final int REGION_SHIFT_X = 3; // 8 sections (128 blocks)
    private static final int REGION_SHIFT_Y = 2; // 4 sections (64 blocks)
    private static final int REGION_SHIFT_Z = 3; // 8 sections (128 blocks)
    private static final int MAX_BATCH_DRAWS = 256; // 8 * 4 * 8

    private static volatile boolean fallbackTriggered = false;

    private static final class FreeRange {
        int offset;
        int length;

        FreeRange(int offset, int length) {
            this.offset = offset;
            this.length = length;
        }
    }

    private static final class Slot {
        final long sectionKey;
        final RegionBuffer region;
        int offsetVertices;
        int capVertices;
        int indexCount;

        Slot(long sectionKey, RegionBuffer region, int offsetVertices, int capVertices, int indexCount) {
            this.sectionKey = sectionKey;
            this.region = region;
            this.offsetVertices = offsetVertices;
            this.capVertices = capVertices;
            this.indexCount = indexCount;
        }
    }

    private static final class RegionBuffer {
        final long regionKey;
        final int originBlockX;
        final int originBlockY;
        final int originBlockZ;
        int vao;
        int vbo;
        int capVertices;
        int usedTop;
        int activeSlots;
        final List<FreeRange> freeList = new ArrayList<>();
        final List<Slot> drawScratch = new ArrayList<>(32);
        boolean queuedForDraw;

        RegionBuffer(long regionKey, int rx, int ry, int rz) {
            this.regionKey = regionKey;
            this.originBlockX = rx << (4 + REGION_SHIFT_X);
            this.originBlockY = ry << (4 + REGION_SHIFT_Y);
            this.originBlockZ = rz << (4 + REGION_SHIFT_Z);
        }

        void ensureGl() {
            if (vao != 0 && vbo != 0) return;
            capVertices = INITIAL_REGION_VERTICES;
            BufferUploader.invalidate();
            vao = GL30.glGenVertexArrays();
            vbo = GL15.glGenBuffers();
            GlStateManager._glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) capVertices * VERTEX_STRIDE, GL15.GL_DYNAMIC_DRAW);
            DefaultVertexFormat.BLOCK.setupBufferState();
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GlStateManager._glBindVertexArray(0);
        }

        int allocate(int neededVertices) {
            int bestIdx = -1;
            int bestLen = Integer.MAX_VALUE;
            for (int i = 0; i < freeList.size(); i++) {
                FreeRange r = freeList.get(i);
                if (r.length >= neededVertices && r.length < bestLen) {
                    bestLen = r.length;
                    bestIdx = i;
                    if (bestLen == neededVertices) break;
                }
            }
            if (bestIdx >= 0) {
                FreeRange r = freeList.get(bestIdx);
                int off = r.offset;
                if (r.length == neededVertices) {
                    freeList.remove(bestIdx);
                } else {
                    r.offset += neededVertices;
                    r.length -= neededVertices;
                }
                return off;
            }
            if (usedTop + neededVertices > capVertices) {
                grow(usedTop + neededVertices);
            }
            int off = usedTop;
            usedTop += neededVertices;
            return off;
        }

        void free(int offset, int length) {
            if (length <= 0) return;
            if (offset + length == usedTop) {
                usedTop = offset;
                // Trim any contiguous trailing free ranges
                boolean trimmed;
                do {
                    trimmed = false;
                    for (int i = freeList.size() - 1; i >= 0; i--) {
                        FreeRange r = freeList.get(i);
                        if (r.offset + r.length == usedTop) {
                            usedTop = r.offset;
                            freeList.remove(i);
                            trimmed = true;
                        }
                    }
                } while (trimmed);
                return;
            }
            // Insert and coalesce adjacent ranges
            FreeRange merged = new FreeRange(offset, length);
            for (int i = freeList.size() - 1; i >= 0; i--) {
                FreeRange r = freeList.get(i);
                if (r.offset + r.length == merged.offset) {
                    merged.offset = r.offset;
                    merged.length += r.length;
                    freeList.remove(i);
                } else if (merged.offset + merged.length == r.offset) {
                    merged.length += r.length;
                    freeList.remove(i);
                }
            }
            freeList.add(merged);
        }

        private void grow(int minVertices) {
            int newCap = Math.max(capVertices * 2, minVertices + (minVertices >> 1));
            int newVbo = GL15.glGenBuffers();
            long oldBytes = (long) usedTop * VERTEX_STRIDE;
            long newBytes = (long) newCap * VERTEX_STRIDE;
            GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, newVbo);
            GL15.glBufferData(GL31.GL_COPY_WRITE_BUFFER, newBytes, GL15.GL_DYNAMIC_DRAW);
            if (oldBytes > 0) {
                GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, vbo);
                GL31.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER, 0, 0, oldBytes);
                GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, 0);
            }
            GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0);
            GlStateManager._glDeleteBuffers(vbo);
            vbo = newVbo;
            capVertices = newCap;

            BufferUploader.invalidate();
            GlStateManager._glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            DefaultVertexFormat.BLOCK.setupBufferState();
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GlStateManager._glBindVertexArray(0);
        }

        void destroy() {
            if (vao != 0) {
                GL30.glDeleteVertexArrays(vao);
                vao = 0;
            }
            if (vbo != 0) {
                GlStateManager._glDeleteBuffers(vbo);
                vbo = 0;
            }
            freeList.clear();
            drawScratch.clear();
            usedTop = 0;
            capVertices = 0;
            activeSlots = 0;
            queuedForDraw = false;
        }
    }

    private static final class LayerArena {
        final Long2ObjectOpenHashMap<RegionBuffer> regions = new Long2ObjectOpenHashMap<>();
        final Long2ObjectOpenHashMap<Slot> sections = new Long2ObjectOpenHashMap<>();
        final List<RegionBuffer> activeDrawRegions = new ArrayList<>();

        void clear() {
            for (RegionBuffer r : regions.values()) {
                r.destroy();
            }
            regions.clear();
            sections.clear();
            activeDrawRegions.clear();
        }
    }

    private static final LayerArena SOLID = new LayerArena();
    private static final LayerArena CUTOUT_MIPPED = new LayerArena();
    private static final LayerArena CUTOUT = new LayerArena();

    // Reusable direct scratch buffers (render-thread only)
    private static ByteBuffer uploadScratch;
    private static IntBuffer countsBuf;
    private static IntBuffer baseVertsBuf;
    private static PointerBuffer zeroOffsetsBuf;
    private static ByteBuffer indirectCmdBuf;
    private static final List<SectionRenderDispatcher.RenderSection> vanillaFallbackScratch = new ArrayList<>();

    // Tier 2 (GL 4.5 / ARB_buffer_storage) 4-segment persistent-coherent staging ring with per-segment fences
    private static int stagingVbo = 0;
    private static ByteBuffer stagingMapped = null;
    private static int stagingSegIdx = 0;
    private static int stagingSegOffset = 0;
    private static final long[] stagingSegFences = new long[STAGING_SEG_COUNT];
    private static boolean stagingTried = false;

    private KarmaRegionArena() {}

    public static boolean isActive() {
        return !fallbackTriggered && KarmaTerrainBackend.isActive();
    }

    public static boolean isSupportedLayer(RenderType layer) {
        return layer == RenderType.solid() || layer == RenderType.cutoutMipped() || layer == RenderType.cutout();
    }

    private static LayerArena arenaFor(RenderType layer) {
        if (layer == RenderType.solid()) return SOLID;
        if (layer == RenderType.cutoutMipped()) return CUTOUT_MIPPED;
        if (layer == RenderType.cutout()) return CUTOUT;
        return null;
    }

    private static long packRegionKey(int rx, int ry, int rz) {
        return (((long) rx & 0x1FFFFFL) << 42) | (((long) rz & 0x1FFFFFL) << 21) | ((long) ry & 0x1FFFFFL);
    }

    private static long packSectionKey(int sx, int sy, int sz) {
        // 22 bits X (±33.5M blocks), 22 bits Z (±33.5M blocks), 20 bits Y (±8.38M blocks)
        return (((long) sx & 0x3FFFFFL) << 42) | (((long) sz & 0x3FFFFFL) << 20) | ((long) sy & 0xFFFFFL);
    }

    /**
     * Uploads a compiled section mesh into its 8x4x8 region VBO with region-local position baking.
     * Caller owns closing {@code meshData} only when this method returns {@code false}.
     * On {@code true}, {@code meshData} is closed by this method.
     */
    public static boolean uploadSection(RenderType layer, BlockPos origin, MeshData meshData) {
        if (!isActive() || !isSupportedLayer(layer) || meshData == null || origin == null) {
            return false;
        }
        RenderSystem.assertOnRenderThread();
        LayerArena arena = arenaFor(layer);
        if (arena == null) return false;

        MeshData.DrawState state = meshData.drawState();
        if (state.mode() != VertexFormat.Mode.QUADS || state.format() != DefaultVertexFormat.BLOCK) {
            removeSectionLayer(layer, origin);
            return false;
        }
        int vertexCount = state.vertexCount();
        int indexCount = state.indexCount();
        if (vertexCount <= 0 || indexCount <= 0) {
            removeSectionLayer(layer, origin);
            return false;
        }
        ByteBuffer src = meshData.vertexBuffer();
        int bytes = vertexCount * VERTEX_STRIDE;
        if (src == null || src.remaining() < bytes) {
            removeSectionLayer(layer, origin);
            return false;
        }

        int sx = origin.getX() >> 4;
        int sy = origin.getY() >> 4;
        int sz = origin.getZ() >> 4;
        int rx = sx >> REGION_SHIFT_X;
        int ry = sy >> REGION_SHIFT_Y;
        int rz = sz >> REGION_SHIFT_Z;
        float lx = (sx & ((1 << REGION_SHIFT_X) - 1)) * 16.0f;
        float ly = (sy & ((1 << REGION_SHIFT_Y) - 1)) * 16.0f;
        float lz = (sz & ((1 << REGION_SHIFT_Z) - 1)) * 16.0f;

        long secKey = packSectionKey(sx, sy, sz);
        long regKey = packRegionKey(rx, ry, rz);

        try {
            ensureDrawScratch();
            if (uploadScratch == null || uploadScratch.capacity() < bytes) {
                if (uploadScratch != null) MemoryUtil.memFree(uploadScratch);
                uploadScratch = MemoryUtil.memAlloc(Math.max(bytes, 65536)).order(ByteOrder.nativeOrder());
            }
            // Copy & bake region-local offset into Position floats (+0, +4, +8)
            uploadScratch.clear();
            int oldLimit = src.limit();
            int srcPos = src.position();
            src.limit(srcPos + bytes);
            uploadScratch.put(src);
            src.position(srcPos);
            src.limit(oldLimit);
            uploadScratch.flip();

            if (lx != 0.0f || ly != 0.0f || lz != 0.0f) {
                for (int off = 0; off < bytes; off += VERTEX_STRIDE) {
                    uploadScratch.putFloat(off, uploadScratch.getFloat(off) + lx);
                    uploadScratch.putFloat(off + 4, uploadScratch.getFloat(off + 4) + ly);
                    uploadScratch.putFloat(off + 8, uploadScratch.getFloat(off + 8) + lz);
                }
            }

            // Release any prior slot for this section before allocating the replacement
            Slot existing = arena.sections.remove(secKey);
            if (existing != null) {
                existing.region.free(existing.offsetVertices, existing.capVertices);
                existing.region.activeSlots--;
            }

            RegionBuffer region = arena.regions.get(regKey);
            if (region == null) {
                region = new RegionBuffer(regKey, rx, ry, rz);
                region.ensureGl();
                arena.regions.put(regKey, region);
            } else {
                region.ensureGl();
            }

            // Align slot slightly (multiple of 4 vertices = 1 quad) to reduce fragmentation on block edits
            int capVerts = (vertexCount + 15) & ~15;
            int offsetVerts = region.allocate(capVerts);
            long dstByteOffset = (long) offsetVerts * VERTEX_STRIDE;

            // Upload via Tier 2 persistent-coherent staging ring when available, else glBufferSubData
            if (!tryUploadViaPersistentStaging(region.vbo, dstByteOffset, uploadScratch, bytes)) {
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, region.vbo);
                GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, dstByteOffset, uploadScratch);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            }

            Slot slot = new Slot(secKey, region, offsetVerts, capVerts, indexCount);
            arena.sections.put(secKey, slot);
            region.activeSlots++;

            meshData.close();
            return true;
        } catch (Throwable t) {
            triggerFallback("uploadSection failed", t);
            return false;
        }
    }

    private static boolean tryUploadViaPersistentStaging(int dstVbo, long dstOffset, ByteBuffer data, int bytes) {
        if (!KarmaRenderCapabilities.supportsPersistentStaging() || !KarmaRenderCapabilities.supportsDirectStateAccess()) {
            return false;
        }
        if (bytes > STAGING_SEG_BYTES) {
            return false;
        }
        if (!stagingTried) {
            stagingTried = true;
            try {
                stagingVbo = GL15.glGenBuffers();
                GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, stagingVbo);
                int flags = GL44.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
                GL44.glBufferStorage(GL31.GL_COPY_READ_BUFFER, STAGING_RING_BYTES, flags);
                stagingMapped = GL30.glMapBufferRange(GL31.GL_COPY_READ_BUFFER, 0, STAGING_RING_BYTES, flags);
                GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, 0);
                if (stagingMapped != null) {
                    stagingMapped.order(ByteOrder.nativeOrder());
                } else {
                    GlStateManager._glDeleteBuffers(stagingVbo);
                    stagingVbo = 0;
                }
            } catch (Throwable t) {
                LOGGER.debug("Persistent staging ring unavailable, using glBufferSubData: {}", t.toString());
                if (stagingVbo != 0) {
                    try { GlStateManager._glDeleteBuffers(stagingVbo); } catch (Throwable ignored) {}
                    stagingVbo = 0;
                }
                stagingMapped = null;
            }
        }
        if (stagingVbo == 0 || stagingMapped == null) {
            return false;
        }
        if (stagingSegOffset + bytes > STAGING_SEG_BYTES) {
            long prevFence = stagingSegFences[stagingSegIdx];
            if (prevFence != 0L) {
                try { GL32.glDeleteSync(prevFence); } catch (Throwable ignored) {}
            }
            stagingSegFences[stagingSegIdx] = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            int nextSeg = (stagingSegIdx + 1) % STAGING_SEG_COUNT;
            long nextFence = stagingSegFences[nextSeg];
            if (nextFence != 0L) {
                int waitRes = GL32.glClientWaitSync(nextFence, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, 5_000_000L);
                if (waitRes != GL32.GL_ALREADY_SIGNALED && waitRes != GL32.GL_CONDITION_SATISFIED) {
                    return false;
                }
                GL32.glDeleteSync(nextFence);
                stagingSegFences[nextSeg] = 0L;
            }
            stagingSegIdx = nextSeg;
            stagingSegOffset = 0;
        }
        int ringOff = stagingSegIdx * STAGING_SEG_BYTES + stagingSegOffset;
        stagingMapped.position(ringOff).limit(ringOff + bytes);
        int oldPos = data.position();
        int oldLim = data.limit();
        data.position(0).limit(bytes);
        stagingMapped.put(data);
        data.position(oldPos).limit(oldLim);
        stagingMapped.limit(stagingMapped.capacity());
        stagingSegOffset += (bytes + 15) & ~15;
        GL45.glCopyNamedBufferSubData(stagingVbo, dstVbo, ringOff, dstOffset, bytes);
        return true;
    }

    /** Removes a section from all opaque/cutout arenas (ignores unaligned sentinel origins like (-1,-1,-1)). */
    public static void removeSection(BlockPos origin) {
        if (origin == null || !RenderSystem.isOnRenderThread()) return;
        if ((origin.getX() & 15) != 0 || (origin.getY() & 15) != 0 || (origin.getZ() & 15) != 0) return;
        int sx = origin.getX() >> 4;
        int sy = origin.getY() >> 4;
        int sz = origin.getZ() >> 4;
        long secKey = packSectionKey(sx, sy, sz);
        removeFromArena(SOLID, secKey);
        removeFromArena(CUTOUT_MIPPED, secKey);
        removeFromArena(CUTOUT, secKey);
    }

    public static void removeSectionLayer(RenderType layer, BlockPos origin) {
        if (origin == null || !RenderSystem.isOnRenderThread()) return;
        if ((origin.getX() & 15) != 0 || (origin.getY() & 15) != 0 || (origin.getZ() & 15) != 0) return;
        LayerArena arena = arenaFor(layer);
        if (arena == null) return;
        long secKey = packSectionKey(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4);
        removeFromArena(arena, secKey);
    }

    public static void pruneMissingLayers(BlockPos origin, Set<RenderType> presentLayers) {
        if (origin == null || !RenderSystem.isOnRenderThread()) return;
        int sx = origin.getX() >> 4;
        int sy = origin.getY() >> 4;
        int sz = origin.getZ() >> 4;
        long secKey = packSectionKey(sx, sy, sz);
        if (!presentLayers.contains(RenderType.solid())) removeFromArena(SOLID, secKey);
        if (!presentLayers.contains(RenderType.cutoutMipped())) removeFromArena(CUTOUT_MIPPED, secKey);
        if (!presentLayers.contains(RenderType.cutout())) removeFromArena(CUTOUT, secKey);
    }

    private static void removeFromArena(LayerArena arena, long secKey) {
        Slot slot = arena.sections.remove(secKey);
        if (slot != null) {
            RegionBuffer r = slot.region;
            r.free(slot.offsetVertices, slot.capVertices);
            r.activeSlots--;
            if (r.activeSlots <= 0) {
                arena.regions.remove(r.regionKey);
                r.destroy();
            }
        }
    }

    /**
     * Renders all visible sections for an opaque/cutout layer using 1 multi-draw per 8x4x8 region.
     * Sections missing from the arena seamlessly fall back to vanilla VertexBuffer draws.
     *
     * @return true if handled (no vanilla loop needed), false if caller should use vanilla loop.
     */
    public static boolean renderLayer(
            RenderType layer,
            ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
            double camX,
            double camY,
            double camZ,
            int uniformLoc,
            Uniform uniform
    ) {
        if (!isActive() || !isSupportedLayer(layer) || visibleSections.isEmpty()) {
            return false;
        }
        LayerArena arena = arenaFor(layer);
        if (arena == null || arena.sections.isEmpty()) {
            return false;
        }

        try {
            ensureDrawScratch();
            arena.activeDrawRegions.clear();
            vanillaFallbackScratch.clear();

            for (int i = 0, n = visibleSections.size(); i < n; i++) {
                SectionRenderDispatcher.RenderSection sec = visibleSections.get(i);
                if (sec.getCompiled().isEmpty(layer)) continue;
                BlockPos o = sec.getOrigin();
                long secKey = packSectionKey(o.getX() >> 4, o.getY() >> 4, o.getZ() >> 4);
                Slot slot = arena.sections.get(secKey);
                if (slot != null && slot.indexCount > 0) {
                    RegionBuffer r = slot.region;
                    if (!r.queuedForDraw) {
                        r.queuedForDraw = true;
                        r.drawScratch.clear();
                        arena.activeDrawRegions.add(r);
                    }
                    r.drawScratch.add(slot);
                } else {
                    vanillaFallbackScratch.add(sec);
                }
            }

            if (!arena.activeDrawRegions.isEmpty()) {
                BufferUploader.invalidate();
                RenderSystem.AutoStorageIndexBuffer seqBuf = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
                boolean useMdi = KarmaRenderCapabilities.supportsMultiDrawIndirect();

                for (int ri = 0, rn = arena.activeDrawRegions.size(); ri < rn; ri++) {
                    RegionBuffer region = arena.activeDrawRegions.get(ri);
                    region.queuedForDraw = false;
                    int drawCount = region.drawScratch.size();
                    if (drawCount == 0 || region.vao == 0) continue;

                    int maxIdx = 0;
                    for (int di = 0; di < drawCount; di++) {
                        int ic = region.drawScratch.get(di).indexCount;
                        if (ic > maxIdx) maxIdx = ic;
                    }

                    GlStateManager._glBindVertexArray(region.vao);
                    seqBuf.bind(maxIdx);
                    // Read index type AFTER seqBuf.bind(maxIdx) in case storage expanded SHORT -> INT!
                    int glIndexType = seqBuf.type().asGLType;

                    if (uniformLoc >= 0) {
                        GL20.glUniform3f(
                                uniformLoc,
                                (float) ((double) region.originBlockX - camX),
                                (float) ((double) region.originBlockY - camY),
                                (float) ((double) region.originBlockZ - camZ)
                        );
                    }

                    boolean drawn = false;
                    if (useMdi && drawCount <= MAX_BATCH_DRAWS) {
                        indirectCmdBuf.clear();
                        for (int di = 0; di < drawCount; di++) {
                            Slot s = region.drawScratch.get(di);
                            KarmaTerrainBackend.putIndirectCommand(indirectCmdBuf, s.indexCount, 0, s.offsetVertices, 0);
                        }
                        indirectCmdBuf.flip();
                        if (KarmaTerrainBackend.uploadIndirectCommands(indirectCmdBuf, drawCount)) {
                            drawn = KarmaTerrainBackend.multiDrawElementsIndirect(GL11.GL_TRIANGLES, glIndexType, drawCount);
                        }
                    }
                    if (!drawn) {
                        // Tier 0 (GL 3.2+ / Intel UHD / macOS / safe fallback): glMultiDrawElementsBaseVertex
                        int offset = 0;
                        while (offset < drawCount) {
                            int batch = Math.min(MAX_BATCH_DRAWS, drawCount - offset);
                            countsBuf.clear();
                            baseVertsBuf.clear();
                            zeroOffsetsBuf.clear();
                            for (int bi = 0; bi < batch; bi++) {
                                Slot s = region.drawScratch.get(offset + bi);
                                countsBuf.put(s.indexCount);
                                baseVertsBuf.put(s.offsetVertices);
                                zeroOffsetsBuf.put(0L);
                            }
                            countsBuf.flip();
                            baseVertsBuf.flip();
                            zeroOffsetsBuf.flip();
                            GL32.glMultiDrawElementsBaseVertex(GL11.GL_TRIANGLES, countsBuf, glIndexType, zeroOffsetsBuf, baseVertsBuf);
                            offset += batch;
                        }
                    }
                    region.drawScratch.clear();
                }
                arena.activeDrawRegions.clear();
                GlStateManager._glBindVertexArray(0);
            }

            // Seamlessly draw any sections that haven't been uploaded into the arena yet
            for (int i = 0, n = vanillaFallbackScratch.size(); i < n; i++) {
                SectionRenderDispatcher.RenderSection sec = vanillaFallbackScratch.get(i);
                VertexBuffer vb = sec.getBuffer(layer);
                BlockPos o = sec.getOrigin();
                if (uniform != null) {
                    float ox = (float) ((double) o.getX() - camX);
                    float oy = (float) ((double) o.getY() - camY);
                    float oz = (float) ((double) o.getZ() - camZ);
                    if (uniformLoc >= 0) {
                        GL20.glUniform3f(uniformLoc, ox, oy, oz);
                    } else {
                        uniform.set(ox, oy, oz);
                        uniform.upload();
                    }
                }
                vb.bind();
                vb.draw();
            }
            vanillaFallbackScratch.clear();
            return true;
        } catch (Throwable t) {
            vanillaFallbackScratch.clear();
            arena.activeDrawRegions.clear();
            triggerFallback("renderLayer failed", t);
            return false;
        }
    }

    private static void ensureDrawScratch() {
        if (countsBuf == null) {
            countsBuf = MemoryUtil.memAllocInt(MAX_BATCH_DRAWS);
            baseVertsBuf = MemoryUtil.memAllocInt(MAX_BATCH_DRAWS);
            zeroOffsetsBuf = MemoryUtil.memAllocPointer(MAX_BATCH_DRAWS);
            indirectCmdBuf = MemoryUtil.memAlloc(MAX_BATCH_DRAWS * 20).order(ByteOrder.nativeOrder());
        }
    }

    public static void clear() {
        if (!RenderSystem.isOnRenderThread()) return;
        SOLID.clear();
        CUTOUT_MIPPED.clear();
        CUTOUT.clear();
    }

    public static void dispose() {
        clear();
        if (RenderSystem.isOnRenderThread()) {
            for (int i = 0; i < STAGING_SEG_COUNT; i++) {
                if (stagingSegFences[i] != 0L) {
                    try { GL32.glDeleteSync(stagingSegFences[i]); } catch (Throwable ignored) {}
                    stagingSegFences[i] = 0L;
                }
            }
            if (stagingVbo != 0) {
                try { GlStateManager._glDeleteBuffers(stagingVbo); } catch (Throwable ignored) {}
            }
        }
        stagingWrapFenceReset();
        if (uploadScratch != null) { MemoryUtil.memFree(uploadScratch); uploadScratch = null; }
        if (countsBuf != null) { MemoryUtil.memFree(countsBuf); countsBuf = null; }
        if (baseVertsBuf != null) { MemoryUtil.memFree(baseVertsBuf); baseVertsBuf = null; }
        if (zeroOffsetsBuf != null) { MemoryUtil.memFree(zeroOffsetsBuf); zeroOffsetsBuf = null; }
        if (indirectCmdBuf != null) { MemoryUtil.memFree(indirectCmdBuf); indirectCmdBuf = null; }
    }

    private static void stagingWrapFenceReset() {
        stagingVbo = 0;
        stagingMapped = null;
        stagingSegIdx = 0;
        stagingSegOffset = 0;
        stagingTried = false;
    }

    private static void triggerFallback(String reason, Throwable t) {
        if (!fallbackTriggered) {
            fallbackTriggered = true;
            LOGGER.warn("KarmaRegionArena: {} ({}), falling back to vanilla section draws", reason, t.toString());
            dispose();
            try {
                net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
                if (mc != null && mc.levelRenderer != null) {
                    mc.levelRenderer.allChanged();
                }
            } catch (Throwable ignored) {}
            return;
        }
        clear();
    }
}
