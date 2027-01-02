package net.neoforged.neoforge.client.render;

import java.nio.ByteBuffer;
import net.neoforged.neoforge.internal.KarmaBetaConfig;
import net.neoforged.neoforge.internal.KarmaRustRuntime;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL43;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Multi-tier Nvidium-inspired terrain rendering helper for KarmaNeoForge.
 *
 * - Tier 0 (Legacy GL 3.2+ / Intel UHD / macOS): CPU batch frustum culling (delegates
 *   to KarmaRustRuntime native SIMD when available, pure Java fallback otherwise) and
 *   normalized Gribb-Hartmann frustum plane extraction.
 * - Tier 1 (GL 4.3+): Indirect draw command buffer encoding (DrawElementsIndirectCommand)
 *   for batched terrain rendering.
 * - Tier 2 (GL 4.5+): Exposes persistent staging / Hi-Z readiness flags.
 * - Tier 3 (NV_mesh_shader / EXT_mesh_shader): Capability-gated Nvidium-class fast path.
 *
 * Toggleable via config/karma-experimental.properties: nvidiumEnabled=true|false
 */
public final class KarmaTerrainBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger("KarmaTerrain");
    private static final int INDIRECT_CMD_BYTES = 20; // 5 x uint32 (count, instanceCount, firstIndex, baseVertex, baseInstance)

    private static volatile boolean fallbackTriggered = false;
    private static int indirectCmdBuffer = 0;
    private static int indirectCmdCapacityBytes = 0;

    private KarmaTerrainBackend() {}

    public static void init() {
        KarmaRenderCapabilities.detect();
    }

    public static boolean isActive() {
        return !fallbackTriggered && KarmaRenderCapabilities.wasEnabledAtBoot() && KarmaRenderCapabilities.isEnabled();
    }

    /**
     * Normalizes 6 Gribb-Hartmann frustum planes (24 floats: a, b, c, d per plane) in place
     * so they are safe for sphere/AABB distance tests and GPU Hi-Z occlusion checks.
     */
    public static void normalizeFrustumPlanes(float[] planes24) {
        if (planes24 == null || planes24.length < 24) {
            return;
        }
        for (int i = 0; i < 24; i += 4) {
            float a = planes24[i];
            float b = planes24[i + 1];
            float c = planes24[i + 2];
            float lenSq = a * a + b * b + c * c;
            if (lenSq > 1e-12f) {
                float inv = 1.0f / (float) Math.sqrt(lenSq);
                planes24[i] = a * inv;
                planes24[i + 1] = b * inv;
                planes24[i + 2] = c * inv;
                planes24[i + 3] *= inv;
            }
        }
    }

    /**
     * Batch frustum-culls N axis-aligned bounding boxes (6 floats per box: minX,minY,minZ,maxX,maxY,maxZ).
     * Works on EVERY GPU including Tier 0 (GL 3.2 / Intel UHD / older cards).
     * Uses KarmaRustRuntime native SIMD path for large batches when enabled.
     *
     * @return number of visible boxes
     */
    public static int cullSectionBoxes(float[] planes24, float[] boxes6, byte[] outVisible, int count) {
        if (count <= 0 || planes24 == null || boxes6 == null || outVisible == null) {
            return 0;
        }
        int n = Math.min(count, Math.min(boxes6.length / 6, outVisible.length));
        if (n <= 0 || planes24.length < 24) {
            return 0;
        }
        if (n >= 1024 && KarmaRustRuntime.isLoaded()) {
            try {
                // Note: KarmaRustRuntime.frustumCullBatch takes (boxes, planes, out, count)!
                return KarmaRustRuntime.frustumCullBatch(boxes6, planes24, outVisible, n);
            } catch (Throwable t) {
                LOGGER.debug("KarmaRustRuntime.frustumCullBatch unavailable, using Java fallback: {}", t.toString());
            }
        }
        int visible = 0;
        for (int i = 0; i < n; i++) {
            int bi = i * 6;
            float minX = boxes6[bi];
            float minY = boxes6[bi + 1];
            float minZ = boxes6[bi + 2];
            float maxX = boxes6[bi + 3];
            float maxY = boxes6[bi + 4];
            float maxZ = boxes6[bi + 5];
            boolean inside = true;
            for (int p = 0; p < 24; p += 4) {
                float a = planes24[p];
                float b = planes24[p + 1];
                float c = planes24[p + 2];
                float d = planes24[p + 3];
                float px = a >= 0f ? maxX : minX;
                float py = b >= 0f ? maxY : minY;
                float pz = c >= 0f ? maxZ : minZ;
                if (a * px + b * py + c * pz + d < 0f) {
                    inside = false;
                    break;
                }
            }
            outVisible[i] = inside ? (byte) 1 : (byte) 0;
            if (inside) {
                visible++;
            }
        }
        return visible;
    }

    /**
     * Uploads DrawElementsIndirectCommand entries for Tier 1+ (GL 4.3+) MultiDrawIndirect execution.
     * Uses buffer orphaning to avoid implicit GPU-CPU stalls while previous draws are in flight.
     * Safe no-op returning false on Tier 0 GPUs or if disabled.
     */
    public static boolean uploadIndirectCommands(ByteBuffer commands, int drawCount) {
        if (!isActive() || !KarmaRenderCapabilities.supportsMultiDrawIndirect() || drawCount <= 0 || commands == null) {
            return false;
        }
        int needed = drawCount * INDIRECT_CMD_BYTES;
        if (commands.remaining() < needed) {
            return false;
        }
        try {
            if (indirectCmdBuffer == 0) {
                indirectCmdBuffer = GL15.glGenBuffers();
            }
            GL15.glBindBuffer(GL43.GL_DRAW_INDIRECT_BUFFER, indirectCmdBuffer);
            if (needed > indirectCmdCapacityBytes) {
                int newCap = Math.max(needed, indirectCmdCapacityBytes * 2);
                if (newCap < 4096) newCap = 4096;
                GL15.glBufferData(GL43.GL_DRAW_INDIRECT_BUFFER, newCap, GL15.GL_STREAM_DRAW);
                indirectCmdCapacityBytes = newCap;
            } else {
                // Orphan previous buffer storage to prevent stalling the driver on in-flight frames.
                GL15.glBufferData(GL43.GL_DRAW_INDIRECT_BUFFER, indirectCmdCapacityBytes, GL15.GL_STREAM_DRAW);
            }
            int prevLimit = commands.limit();
            commands.limit(commands.position() + needed);
            try {
                GL15.glBufferSubData(GL43.GL_DRAW_INDIRECT_BUFFER, 0, commands);
            } finally {
                commands.limit(prevLimit);
            }
            GL15.glBindBuffer(GL43.GL_DRAW_INDIRECT_BUFFER, 0);
            return true;
        } catch (Throwable t) {
            try { GL15.glBindBuffer(GL43.GL_DRAW_INDIRECT_BUFFER, 0); } catch (Throwable ignored) {}
            triggerFallback("uploadIndirectCommands failed", t);
            return false;
        }
    }

    /**
     * Writes one DrawElementsIndirectCommand (20 bytes) into a direct ByteBuffer.
     */
    public static void putIndirectCommand(ByteBuffer out, int indexCount, int firstIndex, int baseVertex, int baseInstance) {
        out.putInt(indexCount);
        out.putInt(1); // instanceCount
        out.putInt(firstIndex);
        out.putInt(baseVertex);
        out.putInt(baseInstance);
    }

    /**
     * Issues a single glMultiDrawElementsIndirect draw call on Tier 1+ GPUs.
     */
    public static boolean multiDrawElementsIndirect(int mode, int indexType, int drawCount) {
        if (!isActive() || !KarmaRenderCapabilities.supportsMultiDrawIndirect() || indirectCmdBuffer == 0 || drawCount <= 0) {
            return false;
        }
        try {
            GL15.glBindBuffer(GL43.GL_DRAW_INDIRECT_BUFFER, indirectCmdBuffer);
            GL43.glMultiDrawElementsIndirect(mode, indexType, MemoryUtil.NULL, drawCount, INDIRECT_CMD_BYTES);
            GL15.glBindBuffer(GL43.GL_DRAW_INDIRECT_BUFFER, 0);
            return true;
        } catch (Throwable t) {
            try { GL15.glBindBuffer(GL43.GL_DRAW_INDIRECT_BUFFER, 0); } catch (Throwable ignored) {}
            triggerFallback("glMultiDrawElementsIndirect failed", t);
            return false;
        }
    }

    public static void dispose() {
        if (indirectCmdBuffer != 0) {
            if (com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()) {
                try {
                    GL15.glDeleteBuffers(indirectCmdBuffer);
                } catch (Throwable ignored) {}
            }
            indirectCmdBuffer = 0;
            indirectCmdCapacityBytes = 0;
        }
    }

    private static void triggerFallback(String reason, Throwable t) {
        if (!fallbackTriggered) {
            fallbackTriggered = true;
            LOGGER.warn("KarmaTerrain: {} ({}), falling back to standard renderer for this session", reason, t.toString());
            try {
                KarmaRegionArena.dispose();
                net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
                if (mc != null && mc.levelRenderer != null) {
                    mc.levelRenderer.allChanged();
                }
            } catch (Throwable ignored) {}
        }
        dispose();
    }
}
