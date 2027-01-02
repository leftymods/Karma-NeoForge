package net.neoforged.neoforge.client.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.ARBBufferStorage;
import org.lwjgl.opengl.ARBDirectStateAccess;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GL45;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Nvidium-inspired Region-Batched Geometry Arena (8x4x8 sections = 128x64x128 blocks per VBO).
 * Uses vanilla {@link DefaultVertexFormat#BLOCK} and vanilla terrain shaders so Mod API hooks
 * ({@code RenderLevelStageEvent}, {@code AddSectionGeometryEvent}, resource packs, and sorted
 * translucent/tripwire rendering) remain 100% intact.
 *
 * <p>GL safety guarantees:
 * <ul>
 *   <li>Saves and restores VAO, VBO, EBO (when VAO 0), indirect, and copy-buffer bindings around
 *       every GL operation and always calls {@link BufferUploader#invalidate()} before touching VAOs.</li>
 *   <li>Configures vertex attributes exclusively via {@code DefaultVertexFormat.BLOCK.setupBufferState()}.</li>
 *   <li>Binds {@code RenderSystem.getSequentialBuffer(QUADS)} inside each arena VAO and reads
 *       {@code seqBuf.type().asGLType} only <em>after</em> {@code seqBuf.bind(globalMaxIdx)}.</li>
 *   <li>Tier 0 ({@code glMultiDrawElementsBaseVertex}) is the default safe path on Intel UHD and macOS.</li>
 *   <li>Tier 1 ({@code glMultiDrawElementsIndirect}) batches all visible regions' 20-byte
 *       {@code DrawElementsIndirectCommand} structs into a single upload per layer with {@code stride = 0}.</li>
 *   <li>Tier 2 persistent-coherent staging uses {@code glMemoryBarrier(GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT)}
 *       before DSA copies, {@code glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT)} before draws/grows,
 *       and leak-free {@code glFenceSync}/{@code glClientWaitSync} ring rotation.</li>
 *   <li>Drains stale GL errors once at init/canary and verifies {@code glGetError()} after arena
 *       uploads/draws for the first 120 frames (plus on init/grow/failures), triggering clean automatic
 *       fallback with the exact failing phase and GL error name on any arena error.</li>
 * </ul>
 */
public final class KarmaRegionArena {
    private static final Logger LOGGER = LoggerFactory.getLogger("KarmaRegionArena");

    private static final int EXPECTED_VERTEX_STRIDE = 32; // DefaultVertexFormat.BLOCK
    private static final int VERTEX_STRIDE = DefaultVertexFormat.BLOCK.getVertexSize();
    private static final int POS_OFFSET = DefaultVertexFormat.BLOCK.getOffset(VertexFormatElement.POSITION);
    private static final boolean FORMAT_COMPATIBLE = (VERTEX_STRIDE == EXPECTED_VERTEX_STRIDE && POS_OFFSET == 0);
    private static final int MAX_REGION_VERTICES = Integer.MAX_VALUE / Math.max(1, VERTEX_STRIDE);

    private static final int INITIAL_REGION_VERTICES = 16384; // 512 KiB per region VBO
    private static final int STAGING_SEG_BYTES = 1024 * 1024;  // 1 MiB per segment
    private static final int STAGING_SEG_COUNT = 4;            // 4 MiB persistent ring
    private static final int STAGING_RING_BYTES = STAGING_SEG_BYTES * STAGING_SEG_COUNT;
    private static final int STAGING_ALIGN = 256;
    private static final long FENCE_WAIT_NANOS = 5_000_000L;

    private static final int REGION_SHIFT_X = 3; // 8 sections (128 blocks)
    private static final int REGION_SHIFT_Y = 2; // 4 sections (64 blocks)
    private static final int REGION_SHIFT_Z = 3; // 8 sections (128 blocks)
    private static final int MAX_BATCH_DRAWS = 256; // 8 * 4 * 8 per region
    private static final int INDIRECT_CMD_BYTES = 20;

    private static final int ERROR_CHECK_LAYER_PASSES = 120 * 3; // first 120 frames across 3 layers
    private static final long MAX_RETAINED_VRAM_BYTES =
            Math.max(128L, Long.getLong("karma.nvidium.maxVramMb", 1536L)) * 1024L * 1024L;

    private static boolean staleDrainedOnce = false;
    private static boolean loggedExternalPreError = false;
    private static boolean loggedFirstDraw = false;
    private static int checkedLayerPasses = 0;
    private static long totalAllocatedVramBytes = 0L;
    private static int statRegions = 0;
    private static int statActiveDraws = 0;
    private static int statRetainedDraws = 0;
    private static int statKeptTotal = 0;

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
        final int secX;
        final int secY;
        final int secZ;
        int offsetVertices;
        int capVertices;
        int indexCount;
        boolean retained;
        long lastDrawPass;

        Slot(long sectionKey, RegionBuffer region, int secX, int secY, int secZ, int offsetVertices, int capVertices, int indexCount) {
            this.sectionKey = sectionKey;
            this.region = region;
            this.secX = secX;
            this.secY = secY;
            this.secZ = secZ;
            this.offsetVertices = offsetVertices;
            this.capVertices = capVertices;
            this.indexCount = indexCount;
        }
    }

    /** Zero-allocation render-thread GL state saver/restorer (never desyncs BufferUploader). */
    private static final class GlStateGuard {
        int prevVao;
        int prevArrayBuf;
        int prevElemBuf;
        int prevIndirectBuf;
        int prevCopyRead;
        int prevCopyWrite;
        boolean savedIndirect;
        boolean savedCopy;

        void capture(boolean includeIndirect, boolean includeCopy) {
            prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            prevArrayBuf = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
            // GL_ELEMENT_ARRAY_BUFFER is part of VAO state, so only snapshot it explicitly when VAO 0 is bound.
            prevElemBuf = (prevVao == 0) ? GL11.glGetInteger(GL15.GL_ELEMENT_ARRAY_BUFFER_BINDING) : 0;
            savedIndirect = includeIndirect && KarmaRenderCapabilities.supportsMultiDrawIndirect();
            prevIndirectBuf = savedIndirect ? GL11.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING) : 0;
            savedCopy = includeCopy;
            prevCopyRead = includeCopy ? GL11.glGetInteger(GL42.GL_COPY_READ_BUFFER_BINDING) : 0;
            prevCopyWrite = includeCopy ? GL11.glGetInteger(GL42.GL_COPY_WRITE_BUFFER_BINDING) : 0;
            BufferUploader.invalidate();
        }

        void restore() {
            BufferUploader.invalidate();
            if (savedCopy) {
                GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, prevCopyRead);
                GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, prevCopyWrite);
            }
            if (savedIndirect) {
                GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, prevIndirectBuf);
            }
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevArrayBuf);
            GlStateManager._glBindVertexArray(prevVao);
            if (prevVao == 0) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, prevElemBuf);
            }
        }
    }

    private static final GlStateGuard GUARD = new GlStateGuard();

    private static final class RegionBuffer {
        final long regionKey;
        final int originBlockX;
        final int originBlockY;
        final int originBlockZ;
        final AABB bounds;
        int vao;
        int vbo;
        int capVertices;
        int usedTop;
        int activeSlots;
        int cmdStartIndex;
        final List<FreeRange> freeList = new ArrayList<>();
        final List<Slot> drawScratch = new ArrayList<>(32);
        final List<Slot> retainedSlots = new ArrayList<>(16);
        boolean queuedForDraw;

        RegionBuffer(long regionKey, int rx, int ry, int rz) {
            this.regionKey = regionKey;
            this.originBlockX = rx << (4 + REGION_SHIFT_X);
            this.originBlockY = ry << (4 + REGION_SHIFT_Y);
            this.originBlockZ = rz << (4 + REGION_SHIFT_Z);
            this.bounds = new AABB(
                    originBlockX, originBlockY, originBlockZ,
                    originBlockX + 128.0, originBlockY + 64.0, originBlockZ + 128.0);
        }

        boolean ensureGl() {
            if (vao != 0 && vbo != 0) {
                return true;
            }
            capVertices = INITIAL_REGION_VERTICES;
            drainExternalGlErrors("ensureGl");
            GUARD.capture(false, false);
            try {
                vao = GL30.glGenVertexArrays();
                vbo = GL15.glGenBuffers();
                if (vao == 0 || vbo == 0) {
                    destroy();
                    KarmaTerrainBackend.triggerFallback("ensureGl returned zero GL handle (vao=" + vao + ", vbo=" + vbo + ")");
                    return false;
                }
                GlStateManager._glBindVertexArray(vao);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) capVertices * VERTEX_STRIDE, GL15.GL_DYNAMIC_DRAW);
                totalAllocatedVramBytes += (long) capVertices * VERTEX_STRIDE;
                DefaultVertexFormat.BLOCK.setupBufferState();
                return checkGlError("ensureGl");
            } finally {
                GUARD.restore();
            }
        }

        int allocate(int neededVertices) {
            if (neededVertices <= 0 || neededVertices > MAX_REGION_VERTICES) {
                return -1;
            }
            int bestIdx = -1;
            int bestLen = Integer.MAX_VALUE;
            for (int i = 0; i < freeList.size(); i++) {
                FreeRange r = freeList.get(i);
                if (r.length >= neededVertices && r.length < bestLen) {
                    bestLen = r.length;
                    bestIdx = i;
                    if (bestLen == neededVertices) {
                        break;
                    }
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
            long requiredTop = (long) usedTop + neededVertices;
            if (requiredTop > MAX_REGION_VERTICES) {
                return -1;
            }
            if (requiredTop > capVertices) {
                if (!grow((int) requiredTop)) {
                    return -1;
                }
            }
            int off = usedTop;
            usedTop += neededVertices;
            return off;
        }

        void free(int offset, int length) {
            if (length <= 0) {
                return;
            }
            if (offset + length == usedTop) {
                usedTop = offset;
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

        private boolean grow(int minVertices) {
            long doubled = (long) capVertices * 2L;
            long padded = (long) minVertices + (minVertices >> 1);
            long newCapLong = Math.min(MAX_REGION_VERTICES, Math.max(doubled, padded));
            if (newCapLong < minVertices) {
                return false;
            }
            int newCap = (int) newCapLong;
            long oldBytes = (long) usedTop * VERTEX_STRIDE;
            long newBytes = newCapLong * VERTEX_STRIDE;

            drainExternalGlErrors("grow");
            flushBufferUpdateBarrier();

            int newVbo = 0;
            GUARD.capture(false, true);
            try {
                newVbo = GL15.glGenBuffers();
                if (newVbo == 0) {
                    KarmaTerrainBackend.triggerFallback("grow: glGenBuffers returned 0");
                    return false;
                }
                GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, newVbo);
                GL15.glBufferData(GL31.GL_COPY_WRITE_BUFFER, newBytes, GL15.GL_DYNAMIC_DRAW);
                if (oldBytes > 0) {
                    GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, vbo);
                    GL31.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER, 0L, 0L, oldBytes);
                }
                int oldVbo = vbo;
                int oldCap = capVertices;
                GlStateManager._glBindVertexArray(vao);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, newVbo);
                DefaultVertexFormat.BLOCK.setupBufferState();
                vbo = newVbo;
                newVbo = 0;
                capVertices = newCap;
                totalAllocatedVramBytes += (long) (newCap - oldCap) * VERTEX_STRIDE;
                GlStateManager._glDeleteBuffers(oldVbo);
                return checkGlError("grow");
            } catch (Throwable t) {
                if (newVbo != 0) {
                    try { GlStateManager._glDeleteBuffers(newVbo); } catch (Throwable ignored) {}
                }
                KarmaTerrainBackend.triggerFallback("grow failed", t);
                return false;
            } finally {
                GUARD.restore();
            }
        }

        void destroy() {
            if (RenderSystem.isOnRenderThread()) {
                if (vao != 0) {
                    try { GL30.glDeleteVertexArrays(vao); } catch (Throwable ignored) {}
                }
                if (vbo != 0) {
                    try { GlStateManager._glDeleteBuffers(vbo); } catch (Throwable ignored) {}
                }
            }
            if (capVertices > 0) {
                totalAllocatedVramBytes = Math.max(0L, totalAllocatedVramBytes - (long) capVertices * VERTEX_STRIDE);
            }
            vao = 0;
            vbo = 0;
            freeList.clear();
            drawScratch.clear();
            retainedSlots.clear();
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
        long drawPassId;
        int lastActiveDraws;
        int lastRetainedDraws;
        int lastRegionsDrawn;
        int keptSlotCount;

        void clear() {
            for (RegionBuffer r : regions.values()) {
                r.destroy();
            }
            regions.clear();
            sections.clear();
            activeDrawRegions.clear();
            lastActiveDraws = 0;
            lastRetainedDraws = 0;
            lastRegionsDrawn = 0;
            keptSlotCount = 0;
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

    // Tier 2 (GL 4.5 / ARB_buffer_storage + DSA) 4-segment persistent-coherent staging ring
    private static int stagingVbo = 0;
    private static ByteBuffer stagingMapped = null;
    private static int stagingSegIdx = 0;
    private static int stagingSegOffset = 0;
    private static final long[] stagingSegFences = new long[STAGING_SEG_COUNT];
    private static boolean stagingTried = false;
    private static boolean stagingDisabled = false;
    private static boolean pendingBufferUpdateBarrier = false;

    private KarmaRegionArena() {}

    public static boolean isActive() {
        return FORMAT_COMPATIBLE && KarmaTerrainBackend.isActive();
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
        return (((long) sx & 0x3FFFFFL) << 42) | (((long) sz & 0x3FFFFFL) << 20) | ((long) sy & 0xFFFFFL);
    }

    private static void drainStaleGlErrorsOnce() {
        if (staleDrainedOnce) {
            return;
        }
        staleDrainedOnce = true;
        int drained = 0;
        int firstErr = GL11.GL_NO_ERROR;
        int err;
        while ((err = GL11.glGetError()) != GL11.GL_NO_ERROR && drained < 64) {
            if (drained == 0) {
                firstErr = err;
            }
            drained++;
        }
        if (drained > 0) {
            LOGGER.debug("KarmaRegionArena: drained {} stale pre-existing GL error(s) at init/canary (first={})",
                    drained, KarmaTerrainBackend.glErrorName(firstErr));
        }
    }

    private static void drainExternalGlErrors(String phase) {
        drainStaleGlErrorsOnce();
        int err = GL11.glGetError();
        if (err != GL11.GL_NO_ERROR) {
            if (!loggedExternalPreError) {
                loggedExternalPreError = true;
                LOGGER.debug("KarmaRegionArena: pre-existing GL error {} before phase '{}' (ignored, not caused by KarmaRegionArena)",
                        KarmaTerrainBackend.glErrorName(err), phase);
            }
            int guard = 0;
            while (GL11.glGetError() != GL11.GL_NO_ERROR && ++guard < 32) {}
        }
    }

    private static boolean checkGlError(String phase) {
        int err = GL11.glGetError();
        if (err == GL11.GL_NO_ERROR) {
            return true;
        }
        String detail = "GL error " + KarmaTerrainBackend.glErrorName(err)
                + " during " + phase
                + " [tier=" + KarmaRenderCapabilities.activeTier()
                + ", gpu=" + KarmaRenderCapabilities.rendererName()
                + ", gl=" + KarmaRenderCapabilities.glVersionString() + "]";
        KarmaTerrainBackend.triggerFallback(detail);
        return false;
    }

    private static void flushBufferUpdateBarrier() {
        if (pendingBufferUpdateBarrier && KarmaRenderCapabilities.supportsPersistentStaging()) {
            GL42.glMemoryBarrier(GL42.GL_BUFFER_UPDATE_BARRIER_BIT);
            pendingBufferUpdateBarrier = false;
        }
    }

    /**
     * Uploads a compiled section mesh into its 8x4x8 region VBO with region-local position baking.
     * Caller owns closing {@code meshData} only when this method returns {@code false}.
     * On {@code true}, {@code meshData} is closed by this method.
     */
    public static boolean uploadSection(RenderType layer, BlockPos origin, MeshData meshData) {
        if (!KarmaTerrainBackend.syncEnabledAndIsActive() || !FORMAT_COMPATIBLE || !isSupportedLayer(layer) || meshData == null || origin == null) {
            return false;
        }
        RenderSystem.assertOnRenderThread();
        if ((origin.getX() & 15) != 0 || (origin.getY() & 15) != 0 || (origin.getZ() & 15) != 0) {
            return false;
        }
        LayerArena arena = arenaFor(layer);
        if (arena == null) {
            return false;
        }

        // Custom-indexed modded sections stay on the vanilla VertexBuffer path.
        if (meshData.indexBuffer() != null) {
            removeSectionLayer(layer, origin);
            return false;
        }
        MeshData.DrawState state = meshData.drawState();
        if (state.mode() != VertexFormat.Mode.QUADS || !DefaultVertexFormat.BLOCK.equals(state.format())) {
            removeSectionLayer(layer, origin);
            return false;
        }
        int vertexCount = state.vertexCount();
        int indexCount = state.indexCount();
        if (vertexCount < 4 || indexCount < 6 || indexCount != state.mode().indexCount(vertexCount)) {
            removeSectionLayer(layer, origin);
            return false;
        }
        ByteBuffer src = meshData.vertexBuffer();
        long bytesLong = (long) vertexCount * VERTEX_STRIDE;
        if (src == null || bytesLong > Integer.MAX_VALUE || src.remaining() < (int) bytesLong) {
            removeSectionLayer(layer, origin);
            return false;
        }
        int bytes = (int) bytesLong;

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
                if (uploadScratch != null) {
                    MemoryUtil.memFree(uploadScratch);
                }
                uploadScratch = MemoryUtil.memAlloc(Math.max(bytes, 65536)).order(ByteOrder.nativeOrder());
            }

            // Copy & bake region-local offset into Position floats at POS_OFFSET (+0, +4, +8).
            uploadScratch.clear();
            int oldLimit = src.limit();
            int srcPos = src.position();
            src.limit(srcPos + bytes);
            try {
                uploadScratch.put(src);
            } finally {
                src.position(srcPos);
                src.limit(oldLimit);
            }
            uploadScratch.flip();

            if (lx != 0.0f || ly != 0.0f || lz != 0.0f) {
                for (int off = POS_OFFSET; off < bytes; off += VERTEX_STRIDE) {
                    uploadScratch.putFloat(off, uploadScratch.getFloat(off) + lx);
                    uploadScratch.putFloat(off + 4, uploadScratch.getFloat(off + 4) + ly);
                    uploadScratch.putFloat(off + 8, uploadScratch.getFloat(off + 8) + lz);
                }
            }

            RegionBuffer region = arena.regions.get(regKey);
            boolean createdRegion = false;
            if (region == null) {
                region = new RegionBuffer(regKey, rx, ry, rz);
                createdRegion = true;
            }
            if (!region.ensureGl()) {
                return false;
            }
            if (createdRegion) {
                arena.regions.put(regKey, region);
            }

            // Release previous slot only after region GL handles and scratch bytes are verified.
            Slot existing = arena.sections.remove(secKey);
            if (existing != null) {
                unretainSlot(arena, existing);
                existing.region.free(existing.offsetVertices, existing.capVertices);
                existing.region.activeSlots--;
                if (existing.region != region && existing.region.activeSlots <= 0) {
                    arena.regions.remove(existing.region.regionKey);
                    existing.region.destroy();
                }
            }

            int capVerts = (vertexCount + 15) & ~15;
            int offsetVerts = region.allocate(capVerts);
            if (offsetVerts < 0) {
                if (region.activeSlots <= 0) {
                    arena.regions.remove(region.regionKey);
                    region.destroy();
                }
                return false;
            }
            long dstByteOffset = (long) offsetVerts * VERTEX_STRIDE;

            boolean uploaded = false;
            if (KarmaRenderCapabilities.supportsPersistentStaging() && !stagingDisabled) {
                uploaded = tryUploadViaPersistentStaging(region.vbo, dstByteOffset, uploadScratch, bytes);
                if (KarmaTerrainBackend.wasFallbackTripped()) {
                    return false;
                }
            }
            if (!uploaded) {
                boolean checkErr = checkedLayerPasses < ERROR_CHECK_LAYER_PASSES;
                if (checkErr) {
                    drainExternalGlErrors("uploadSubData");
                }
                GUARD.capture(false, false);
                try {
                    GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, region.vbo);
                    uploadScratch.position(0).limit(bytes);
                    GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, dstByteOffset, uploadScratch);
                    if (checkErr && !checkGlError("uploadSubData")) {
                        return false;
                    }
                } finally {
                    GUARD.restore();
                }
            }

            Slot slot = new Slot(secKey, region, sx, sy, sz, offsetVerts, capVerts, indexCount);
            arena.sections.put(secKey, slot);
            region.activeSlots++;

            meshData.close();
            return true;
        } catch (Throwable t) {
            int err = GL11.glGetError();
            String suffix = err != GL11.GL_NO_ERROR ? " [" + KarmaTerrainBackend.glErrorName(err) + "]" : "";
            KarmaTerrainBackend.triggerFallback("uploadSection failed" + suffix, t);
            return false;
        }
    }

    private static boolean tryUploadViaPersistentStaging(int dstVbo, long dstOffset, ByteBuffer data, int bytes) {
        if (stagingDisabled || bytes <= 0 || bytes > STAGING_SEG_BYTES) {
            return false;
        }
        int alignedBytes = (bytes + (STAGING_ALIGN - 1)) & ~(STAGING_ALIGN - 1);
        if (!stagingTried) {
            stagingTried = true;
            initPersistentStaging();
        }
        if (stagingVbo == 0 || stagingMapped == null || stagingDisabled) {
            return false;
        }

        // Rotate segments cleanly only after the target segment's prior fence has signaled.
        if (stagingSegOffset + alignedBytes > STAGING_SEG_BYTES) {
            int nextSeg = (stagingSegIdx + 1) % STAGING_SEG_COUNT;
            long nextFence = stagingSegFences[nextSeg];
            if (nextFence != 0L) {
                int waitRes = GL32.glClientWaitSync(nextFence, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, FENCE_WAIT_NANOS);
                if (waitRes == GL32.GL_WAIT_FAILED) {
                    disableStaging("glClientWaitSync returned GL_WAIT_FAILED (" + KarmaTerrainBackend.glErrorName(GL11.glGetError()) + ")");
                    return false;
                }
                if (waitRes != GL32.GL_ALREADY_SIGNALED && waitRes != GL32.GL_CONDITION_SATISFIED) {
                    // Timeout: leave current segment fence untouched; caller falls back to ordered glBufferSubData.
                    return false;
                }
                GL32.glDeleteSync(nextFence);
                stagingSegFences[nextSeg] = 0L;
            }
            long curFence = stagingSegFences[stagingSegIdx];
            if (curFence != 0L) {
                GL32.glDeleteSync(curFence);
            }
            stagingSegFences[stagingSegIdx] = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            stagingSegIdx = nextSeg;
            stagingSegOffset = 0;
        }

        boolean checkErr = checkedLayerPasses < ERROR_CHECK_LAYER_PASSES;
        if (checkErr) {
            drainExternalGlErrors("uploadStaging");
        }
        int ringOff = stagingSegIdx * STAGING_SEG_BYTES + stagingSegOffset;
        int oldDataPos = data.position();
        int oldDataLim = data.limit();
        try {
            stagingMapped.position(ringOff).limit(ringOff + bytes);
            data.position(0).limit(bytes);
            stagingMapped.put(data);
        } finally {
            stagingMapped.limit(stagingMapped.capacity());
            data.position(oldDataPos).limit(oldDataLim);
        }
        stagingSegOffset += alignedBytes;

        GL42.glMemoryBarrier(GL44.GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT);
        if (KarmaRenderCapabilities.useCoreOpenGL45()) {
            GL45.glCopyNamedBufferSubData(stagingVbo, dstVbo, ringOff, dstOffset, bytes);
        } else {
            ARBDirectStateAccess.glCopyNamedBufferSubData(stagingVbo, dstVbo, ringOff, dstOffset, bytes);
        }
        pendingBufferUpdateBarrier = true;

        if (checkErr) {
            int err = GL11.glGetError();
            if (err != GL11.GL_NO_ERROR) {
                KarmaTerrainBackend.triggerFallback(
                        "GL error " + KarmaTerrainBackend.glErrorName(err)
                                + " during uploadStaging [tier=" + KarmaRenderCapabilities.activeTier()
                                + ", gpu=" + KarmaRenderCapabilities.rendererName() + "]"
                );
                return false;
            }
        }
        return true;
    }

    private static void initPersistentStaging() {
        drainExternalGlErrors("stagingInit");
        int flags = GL30.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
        GUARD.capture(false, true);
        try {
            int buf = GL15.glGenBuffers();
            if (buf == 0) {
                disableStaging("glGenBuffers returned 0");
                return;
            }
            GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, buf);
            if (KarmaRenderCapabilities.useCoreOpenGL44()) {
                GL44.glBufferStorage(GL31.GL_COPY_READ_BUFFER, STAGING_RING_BYTES, flags);
            } else {
                ARBBufferStorage.glBufferStorage(GL31.GL_COPY_READ_BUFFER, STAGING_RING_BYTES, flags);
            }
            int storageErr = GL11.glGetError();
            if (storageErr != GL11.GL_NO_ERROR) {
                GlStateManager._glDeleteBuffers(buf);
                disableStaging("glBufferStorage failed with " + KarmaTerrainBackend.glErrorName(storageErr));
                return;
            }
            ByteBuffer mapped = GL30.glMapBufferRange(GL31.GL_COPY_READ_BUFFER, 0L, STAGING_RING_BYTES, flags);
            int mapErr = GL11.glGetError();
            if (mapped == null || mapErr != GL11.GL_NO_ERROR) {
                GlStateManager._glDeleteBuffers(buf);
                disableStaging("glMapBufferRange failed (mapped=" + (mapped != null) + ", err=" + KarmaTerrainBackend.glErrorName(mapErr) + ")");
                return;
            }
            mapped.order(ByteOrder.nativeOrder());
            stagingVbo = buf;
            stagingMapped = mapped;
        } catch (Throwable t) {
            disableStaging("persistent staging init exception: " + t.toString());
        } finally {
            GUARD.restore();
        }
    }

    private static void disableStaging(String reason) {
        if (!stagingDisabled) {
            stagingDisabled = true;
            LOGGER.warn("KarmaRegionArena: persistent staging unavailable ({}), using glBufferSubData", reason);
        }
        destroyStagingBuffer();
    }

    /**
     * Marks a section as retained (for Nvidium-style far region cache) when unloaded due to
     * camera movement, or removes it immediately when keep-cache is disabled.
     */
    public static void removeSection(BlockPos origin) {
        if (origin == null || !RenderSystem.isOnRenderThread()) return;
        if ((origin.getX() & 15) != 0 || (origin.getY() & 15) != 0 || (origin.getZ() & 15) != 0) return;
        long secKey = packSectionKey(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4);
        boolean retain = KarmaTerrainBackend.isActive() && KarmaTerrainBackend.getRegionKeepDistance() > 0;
        if (retain) {
            retainInArena(SOLID, secKey);
            retainInArena(CUTOUT_MIPPED, secKey);
            retainInArena(CUTOUT, secKey);
        } else {
            removeFromArena(SOLID, secKey);
            removeFromArena(CUTOUT_MIPPED, secKey);
            removeFromArena(CUTOUT, secKey);
        }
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
        if (origin == null || presentLayers == null || !RenderSystem.isOnRenderThread()) return;
        if ((origin.getX() & 15) != 0 || (origin.getY() & 15) != 0 || (origin.getZ() & 15) != 0) return;
        long secKey = packSectionKey(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4);
        if (!presentLayers.contains(RenderType.solid())) removeFromArena(SOLID, secKey);
        if (!presentLayers.contains(RenderType.cutoutMipped())) removeFromArena(CUTOUT_MIPPED, secKey);
        if (!presentLayers.contains(RenderType.cutout())) removeFromArena(CUTOUT, secKey);
    }

    private static void retainInArena(LayerArena arena, long secKey) {
        Slot slot = arena.sections.get(secKey);
        if (slot != null && !slot.retained) {
            slot.retained = true;
            slot.region.retainedSlots.add(slot);
            arena.keptSlotCount++;
        }
    }

    private static void unretainSlot(LayerArena arena, Slot slot) {
        if (slot.retained) {
            slot.retained = false;
            slot.region.retainedSlots.remove(slot);
            if (arena.keptSlotCount > 0) arena.keptSlotCount--;
        }
    }

    private static void removeFromArena(LayerArena arena, long secKey) {
        Slot slot = arena.sections.remove(secKey);
        if (slot != null) {
            unretainSlot(arena, slot);
            RegionBuffer r = slot.region;
            r.free(slot.offsetVertices, slot.capVertices);
            r.activeSlots--;
            if (r.activeSlots <= 0) {
                arena.regions.remove(r.regionKey);
                r.destroy();
            }
        }
    }

    private static void evictRetained(LayerArena arena, double camX, double camZ, int keepChunks) {
        double maxDistBlocks = (keepChunks + 8) * 16.0;
        double maxDistSq = maxDistBlocks * maxDistBlocks;
        boolean overVram = totalAllocatedVramBytes > MAX_RETAINED_VRAM_BYTES;
        List<Slot> toRemove = null;
        for (RegionBuffer r : arena.regions.values()) {
            if (r.retainedSlots.isEmpty()) continue;
            for (int i = r.retainedSlots.size() - 1; i >= 0; i--) {
                Slot s = r.retainedSlots.get(i);
                double dx = (s.secX * 16.0 + 8.0) - camX;
                double dz = (s.secZ * 16.0 + 8.0) - camZ;
                if (dx * dx + dz * dz > maxDistSq || overVram) {
                    if (toRemove == null) toRemove = new ArrayList<>();
                    toRemove.add(s);
                }
            }
        }
        if (toRemove != null) {
            if (overVram) {
                toRemove.sort((a, b) -> {
                    double dax = (a.secX * 16.0 + 8.0) - camX;
                    double daz = (a.secZ * 16.0 + 8.0) - camZ;
                    double dbx = (b.secX * 16.0 + 8.0) - camX;
                    double dbz = (b.secZ * 16.0 + 8.0) - camZ;
                    return Double.compare(dbx * dbx + dbz * dbz, dax * dax + daz * daz);
                });
            }
            for (int i = 0; i < toRemove.size(); i++) {
                Slot s = toRemove.get(i);
                removeFromArena(arena, s.sectionKey);
                if (overVram && totalAllocatedVramBytes <= (MAX_RETAINED_VRAM_BYTES * 3L) / 4L) {
                    break;
                }
            }
        }
    }

    public static boolean renderLayer(
            RenderType layer,
            ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
            double camX,
            double camY,
            double camZ,
            int uniformLoc,
            Uniform uniform
    ) {
        return renderLayer(layer, visibleSections, camX, camY, camZ, uniformLoc, uniform, null);
    }

    /**
     * Renders all visible sections (plus retained far regions within {@code regionKeepDistance})
     * for an opaque/cutout layer using 1 multi-draw per 8x4x8 region.
     */
    public static boolean renderLayer(
            RenderType layer,
            ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
            double camX,
            double camY,
            double camZ,
            int uniformLoc,
            Uniform uniform,
            Frustum frustum
    ) {
        if (!KarmaTerrainBackend.syncEnabledAndIsActive() || !FORMAT_COMPATIBLE || !isSupportedLayer(layer) || visibleSections.isEmpty()) {
            return false;
        }
        LayerArena arena = arenaFor(layer);
        if (arena == null || arena.sections.isEmpty()) {
            return false;
        }

        boolean verifyGl = checkedLayerPasses < ERROR_CHECK_LAYER_PASSES;
        boolean useDirectUniform = uniform != null && uniformLoc >= 0 && uniform.getType() == Uniform.UT_FLOAT3;
        int keepChunks = KarmaTerrainBackend.getRegionKeepDistance();
        long passId = ++arena.drawPassId;

        if (keepChunks > 0 && (passId % 60L) == 0L) {
            evictRetained(arena, camX, camZ, keepChunks);
        }

        try {
            ensureDrawScratch();
            arena.activeDrawRegions.clear();
            vanillaFallbackScratch.clear();

            int globalMaxIdx = 0;
            int totalDraws = 0;
            int activeDraws = 0;
            int retainedDraws = 0;

            for (int i = 0, n = visibleSections.size(); i < n; i++) {
                SectionRenderDispatcher.RenderSection sec = visibleSections.get(i);
                if (sec.getCompiled().isEmpty(layer)) continue;
                BlockPos o = sec.getOrigin();
                long secKey = packSectionKey(o.getX() >> 4, o.getY() >> 4, o.getZ() >> 4);
                Slot slot = arena.sections.get(secKey);
                if (slot != null && slot.indexCount > 0 && slot.region.vao != 0 && slot.region.vbo != 0) {
                    if (slot.retained) {
                        unretainSlot(arena, slot);
                    }
                    slot.lastDrawPass = passId;
                    RegionBuffer r = slot.region;
                    if (!r.queuedForDraw) {
                        r.queuedForDraw = true;
                        r.drawScratch.clear();
                        arena.activeDrawRegions.add(r);
                    }
                    r.drawScratch.add(slot);
                    totalDraws++;
                    activeDraws++;
                    if (slot.indexCount > globalMaxIdx) {
                        globalMaxIdx = slot.indexCount;
                    }
                } else {
                    vanillaFallbackScratch.add(sec);
                }
            }

            // Nvidium-style retained far-region pass (draws previously visited chunks beyond server view distance).
            if (keepChunks > 0 && arena.keptSlotCount > 0) {
                double maxBlockDist = keepChunks * 16.0;
                double maxBlockDistSq = maxBlockDist * maxBlockDist;
                double regionRadiusPad = maxBlockDist + 160.0;
                double regionPadSq = regionRadiusPad * regionRadiusPad;
                for (RegionBuffer r : arena.regions.values()) {
                    if (r.retainedSlots.isEmpty() || r.vao == 0 || r.vbo == 0) continue;
                    double rcx = r.originBlockX + 64.0 - camX;
                    double rcz = r.originBlockZ + 64.0 - camZ;
                    if (rcx * rcx + rcz * rcz > regionPadSq) continue;
                    if (frustum != null && !frustum.isVisible(r.bounds)) {
                        continue;
                    }
                    for (int si = 0, sn = r.retainedSlots.size(); si < sn; si++) {
                        Slot s = r.retainedSlots.get(si);
                        if (s.lastDrawPass == passId || s.indexCount <= 0) continue;
                        double dx = (s.secX * 16.0 + 8.0) - camX;
                        double dz = (s.secZ * 16.0 + 8.0) - camZ;
                        if (dx * dx + dz * dz > maxBlockDistSq) continue;
                        if (!r.queuedForDraw) {
                            r.queuedForDraw = true;
                            r.drawScratch.clear();
                            arena.activeDrawRegions.add(r);
                        }
                        r.drawScratch.add(s);
                        totalDraws++;
                        retainedDraws++;
                        if (s.indexCount > globalMaxIdx) {
                            globalMaxIdx = s.indexCount;
                        }
                    }
                }
            }

            arena.lastActiveDraws = activeDraws;
            arena.lastRetainedDraws = retainedDraws;
            arena.lastRegionsDrawn = arena.activeDrawRegions.size();
            if (layer == RenderType.solid()) {
                statRegions = SOLID.lastRegionsDrawn + CUTOUT_MIPPED.lastRegionsDrawn + CUTOUT.lastRegionsDrawn;
                statActiveDraws = SOLID.lastActiveDraws + CUTOUT_MIPPED.lastActiveDraws + CUTOUT.lastActiveDraws;
                statRetainedDraws = SOLID.lastRetainedDraws + CUTOUT_MIPPED.lastRetainedDraws + CUTOUT.lastRetainedDraws;
                statKeptTotal = SOLID.keptSlotCount + CUTOUT_MIPPED.keptSlotCount + CUTOUT.keptSlotCount;
            }

            if (!arena.activeDrawRegions.isEmpty() && totalDraws > 0 && globalMaxIdx > 0) {
                if (verifyGl) {
                    drainExternalGlErrors("renderLayer");
                    if (useDirectUniform && GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM) == 0) {
                        KarmaTerrainBackend.triggerFallback("renderLayer: GL_CURRENT_PROGRAM is 0 before terrain draw");
                        return false;
                    }
                }

                flushBufferUpdateBarrier();

                RenderSystem.AutoStorageIndexBuffer seqBuf = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
                boolean useMdi = KarmaRenderCapabilities.supportsMultiDrawIndirect();
                boolean mdiReady = false;

                // Batch ALL visible regions' indirect commands into ONE upload per layer (no per-region orphan!).
                if (useMdi) {
                    ensureIndirectScratch(totalDraws);
                    indirectCmdBuf.clear();
                    int cmdCursor = 0;
                    for (int ri = 0, rn = arena.activeDrawRegions.size(); ri < rn; ri++) {
                        RegionBuffer region = arena.activeDrawRegions.get(ri);
                        region.cmdStartIndex = cmdCursor;
                        for (int di = 0, dn = region.drawScratch.size(); di < dn; di++) {
                            Slot s = region.drawScratch.get(di);
                            KarmaTerrainBackend.putIndirectCommand(indirectCmdBuf, s.indexCount, 0, s.offsetVertices, 0);
                            cmdCursor++;
                        }
                    }
                    indirectCmdBuf.flip();
                    if (cmdCursor > 0) {
                        mdiReady = KarmaTerrainBackend.uploadIndirectCommands(indirectCmdBuf, cmdCursor, verifyGl);
                        if (!mdiReady && KarmaTerrainBackend.wasFallbackTripped()) {
                            return false;
                        }
                    }
                }

                GUARD.capture(mdiReady, false);
                try {
                    if (mdiReady) {
                        int indirectBufId = KarmaTerrainBackend.indirectCommandBufferId();
                        if (indirectBufId == 0) {
                            mdiReady = false;
                        } else {
                            GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, indirectBufId);
                        }
                    }

                    for (int ri = 0, rn = arena.activeDrawRegions.size(); ri < rn; ri++) {
                        RegionBuffer region = arena.activeDrawRegions.get(ri);
                        region.queuedForDraw = false;
                        int drawCount = region.drawScratch.size();
                        if (drawCount == 0 || region.vao == 0 || region.vbo == 0) {
                            region.drawScratch.clear();
                            continue;
                        }

                        GlStateManager._glBindVertexArray(region.vao);
                        seqBuf.bind(globalMaxIdx);
                        // Read index type strictly AFTER seqBuf.bind(...) in case SHORT expanded to INT.
                        int glIndexType = seqBuf.type().asGLType;

                        if (verifyGl) {
                            int boundEbo = GL11.glGetInteger(GL15.GL_ELEMENT_ARRAY_BUFFER_BINDING);
                            if (boundEbo == 0) {
                                KarmaTerrainBackend.triggerFallback("renderLayer: GL_ELEMENT_ARRAY_BUFFER_BINDING is 0 inside arena VAO");
                                return false;
                            }
                            if (glIndexType != GL11.GL_UNSIGNED_SHORT && glIndexType != GL11.GL_UNSIGNED_INT) {
                                KarmaTerrainBackend.triggerFallback("renderLayer: unexpected index type " + glIndexType);
                                return false;
                            }
                        }

                        if (uniform != null) {
                            float ox = (float) ((double) region.originBlockX - camX);
                            float oy = (float) ((double) region.originBlockY - camY);
                            float oz = (float) ((double) region.originBlockZ - camZ);
                            if (useDirectUniform) {
                                GL20.glUniform3f(uniformLoc, ox, oy, oz);
                            } else {
                                uniform.set(ox, oy, oz);
                                uniform.upload();
                            }
                        }

                        if (mdiReady) {
                            long offsetBytes = (long) region.cmdStartIndex * INDIRECT_CMD_BYTES;
                            if (!KarmaTerrainBackend.issueBoundMultiDrawElementsIndirect(GL11.GL_TRIANGLES, glIndexType, offsetBytes, drawCount)) {
                                return false;
                            }
                            if (verifyGl && !checkGlError("drawMdi")) {
                                return false;
                            }
                        } else {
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
                                if (verifyGl && !checkGlError("drawBaseVertex")) {
                                    return false;
                                }
                                offset += batch;
                            }
                        }
                        region.drawScratch.clear();
                    }
                    arena.activeDrawRegions.clear();
                } finally {
                    resetQueuedFlags(arena.activeDrawRegions);
                    arena.activeDrawRegions.clear();
                    GUARD.restore();
                }

                if (verifyGl) {
                    checkedLayerPasses++;
                }
                if (!loggedFirstDraw && totalDraws > 0) {
                    loggedFirstDraw = true;
                    LOGGER.info(
                            "KarmaRegionArena: FIRST DRAW ok — tier={} gpu='{}' regions={} active={} retained={} vram={} MB keep={}ch",
                            KarmaRenderCapabilities.executionTier(),
                            KarmaRenderCapabilities.rendererName(),
                            arena.lastRegionsDrawn,
                            activeDraws,
                            retainedDraws,
                            String.format(Locale.ROOT, "%.1f", totalAllocatedVramBytes / (1024.0 * 1024.0)),
                            keepChunks
                    );
                }
            }

            // Seamlessly draw any sections not yet uploaded into the arena.
            for (int i = 0, n = vanillaFallbackScratch.size(); i < n; i++) {
                SectionRenderDispatcher.RenderSection sec = vanillaFallbackScratch.get(i);
                VertexBuffer vb = sec.getBuffer(layer);
                if (vb == null || vb.isInvalid()) continue;
                BlockPos o = sec.getOrigin();
                if (uniform != null) {
                    float ox = (float) ((double) o.getX() - camX);
                    float oy = (float) ((double) o.getY() - camY);
                    float oz = (float) ((double) o.getZ() - camZ);
                    if (useDirectUniform) {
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
            resetQueuedFlags(arena.activeDrawRegions);
            arena.activeDrawRegions.clear();
            vanillaFallbackScratch.clear();
            KarmaTerrainBackend.triggerFallback("renderLayer failed", t);
            return false;
        }
    }

    private static void resetQueuedFlags(List<RegionBuffer> regions) {
        for (int i = 0, n = regions.size(); i < n; i++) {
            RegionBuffer r = regions.get(i);
            r.queuedForDraw = false;
            r.drawScratch.clear();
        }
    }

    private static void ensureDrawScratch() {
        if (countsBuf == null) {
            countsBuf = MemoryUtil.memAllocInt(MAX_BATCH_DRAWS);
            baseVertsBuf = MemoryUtil.memAllocInt(MAX_BATCH_DRAWS);
            zeroOffsetsBuf = MemoryUtil.memAllocPointer(MAX_BATCH_DRAWS);
        }
    }

    private static void ensureIndirectScratch(int drawCount) {
        int neededBytes = drawCount * INDIRECT_CMD_BYTES;
        if (indirectCmdBuf == null || indirectCmdBuf.capacity() < neededBytes) {
            if (indirectCmdBuf != null) {
                MemoryUtil.memFree(indirectCmdBuf);
            }
            int allocBytes = Math.max(neededBytes, MAX_BATCH_DRAWS * INDIRECT_CMD_BYTES);
            indirectCmdBuf = MemoryUtil.memAlloc(allocBytes).order(ByteOrder.nativeOrder());
        }
    }

    static void clearIfOnRenderThread() {
        if (RenderSystem.isOnRenderThread()) {
            clear();
        }
    }

    public static String debugOverlayLine() {
        if (KarmaTerrainBackend.wasFallbackTripped()) {
            return "Karma: Arena FALLBACK";
        }
        String tier = KarmaRenderCapabilities.executionTier().name().replace("TIER_", "T");
        if (!KarmaTerrainBackend.isActive()) {
            return "Karma: Arena OFF (" + tier + ")";
        }
        double vramMb = totalAllocatedVramBytes / (1024.0 * 1024.0);
        int keep = KarmaTerrainBackend.getRegionKeepDistance();
        return String.format(Locale.ROOT,
                "Karma: %s %dr/%dd kept=%d/%d %.0fMB (%dch)",
                tier,
                statRegions,
                statActiveDraws + statRetainedDraws,
                statRetainedDraws,
                statKeptTotal,
                vramMb,
                keep);
    }

    public static void clear() {
        if (!RenderSystem.isOnRenderThread()) return;
        SOLID.clear();
        CUTOUT_MIPPED.clear();
        CUTOUT.clear();
        statRegions = 0;
        statActiveDraws = 0;
        statRetainedDraws = 0;
        statKeptTotal = 0;
        pendingBufferUpdateBarrier = false;
    }

    private static void destroyStagingBuffer() {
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
        stagingVbo = 0;
        stagingMapped = null;
        stagingSegIdx = 0;
        stagingSegOffset = 0;
        pendingBufferUpdateBarrier = false;
    }

    public static void dispose() {
        clear();
        destroyStagingBuffer();
        stagingTried = false;
        stagingDisabled = false;
        checkedLayerPasses = 0;
        if (uploadScratch != null) { MemoryUtil.memFree(uploadScratch); uploadScratch = null; }
        if (countsBuf != null) { MemoryUtil.memFree(countsBuf); countsBuf = null; }
        if (baseVertsBuf != null) { MemoryUtil.memFree(baseVertsBuf); baseVertsBuf = null; }
        if (zeroOffsetsBuf != null) { MemoryUtil.memFree(zeroOffsetsBuf); zeroOffsetsBuf = null; }
        if (indirectCmdBuf != null) { MemoryUtil.memFree(indirectCmdBuf); indirectCmdBuf = null; }
    }
}
