package net.neoforged.neoforge.client.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.ByteBuffer;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.internal.KarmaRustRuntime;
import org.lwjgl.opengl.ARBMultiDrawIndirect;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL43;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Facade for KarmaNeoForge's Nvidium-inspired terrain backend.
 *
 * <p>Deliberately does not import {@code KarmaBetaConfig} so it stays decoupled until wired via
 * {@link #setEnabledSupplier(BooleanSupplier)} (e.g. {@code KarmaBetaConfig::isNvidiumEnabled})
 * or {@link #setEnabled(boolean)}. Default state is {@code false} until wired.
 *
 * <p>Supports live toggling without restarting (unless an OpenGL fallback tripped during this session,
 * in which case fallback stays latched for safety).
 */
public final class KarmaTerrainBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger("KarmaTerrain");
    private static final int INDIRECT_CMD_BYTES = 20; // 5 x uint32 (count, instanceCount, firstIndex, baseVertex, baseInstance)

    private static volatile boolean fallbackTriggered = false;
    private static volatile boolean runtimeEnabled = false;
    private static volatile BooleanSupplier enabledSupplier = null;
    private static volatile IntSupplier regionKeepDistanceSupplier = null;
    private static volatile int runtimeRegionKeepDistance = 0;
    private static volatile boolean lastSyncedEnabled = false;
    private static volatile boolean rebuildPending = false;

    private static int indirectCmdBuffer = 0;
    private static int indirectCmdCapacityBytes = 0;

    private KarmaTerrainBackend() {}

    public static void init() {
        KarmaRenderCapabilities.detect();
        lastSyncedEnabled = isEnabled();
    }

    /**
     * Binds a live config supplier (for example {@code KarmaBetaConfig::isNvidiumEnabled}).
     * Changes are detected automatically without requiring a restart.
     */
    public static void setEnabledSupplier(BooleanSupplier supplier) {
        enabledSupplier = supplier;
        syncEnabledState();
    }

    public static void setRegionKeepDistanceSupplier(IntSupplier supplier) {
        regionKeepDistanceSupplier = supplier;
    }

    public static int getRegionKeepDistance() {
        if (!isActive()) return 0;
        IntSupplier sup = regionKeepDistanceSupplier;
        int val = sup != null ? sup.getAsInt() : runtimeRegionKeepDistance;
        return Math.max(0, Math.min(128, val));
    }

    public static float getEffectiveFogDistance(float vanillaDistance) {
        if (!isActive()) return vanillaDistance;
        int keepBlocks = getRegionKeepDistance() * 16;
        return keepBlocks > 0 ? Math.max(vanillaDistance, (float) keepBlocks) : vanillaDistance;
    }

    public static String debugOverlayLine() {
        if (KarmaRenderCapabilities.hardwareTier() == KarmaRenderCapabilities.Tier.OFF && !fallbackTriggered) {
            return null;
        }
        return KarmaRegionArena.debugOverlayLine();
    }

    /**
     * Sets the backend enable flag directly (clears any previously bound supplier).
     * Does not trip {@link #wasFallbackTripped()}.
     */
    public static void setEnabled(boolean enabled) {
        enabledSupplier = null;
        runtimeEnabled = enabled;
        syncEnabledState();
    }

    public static boolean isEnabled() {
        BooleanSupplier sup = enabledSupplier;
        return sup != null ? sup.getAsBoolean() : runtimeEnabled;
    }

    public static boolean isActive() {
        return !fallbackTriggered && isEnabled() && KarmaRenderCapabilities.activeTier() != KarmaRenderCapabilities.Tier.OFF;
    }

    public static boolean wasFallbackTripped() {
        return fallbackTriggered;
    }

    public static KarmaRenderCapabilities.Tier activeTier() {
        return KarmaRenderCapabilities.activeTier();
    }

    public static String statusLabel() {
        return KarmaRenderCapabilities.statusLabel();
    }

    /**
     * Checks for live enable/disable transitions. When toggled, clears stale arena state and
     * schedules a single deferred {@code levelRenderer.allChanged()} so sections re-upload cleanly.
     */
    static boolean syncEnabledAndIsActive() {
        syncEnabledState();
        return isActive();
    }

    private static void syncEnabledState() {
        boolean current = isEnabled();
        if (current != lastSyncedEnabled) {
            lastSyncedEnabled = current;
            LOGGER.info("KarmaTerrain: active={} (exec={}, hardware={}, fallback={})",
                    current && !fallbackTriggered, KarmaRenderCapabilities.executionTier(),
                    KarmaRenderCapabilities.hardwareTier(), fallbackTriggered);
            if (!fallbackTriggered) {
                if (!current && RenderSystem.isOnRenderThread()) {
                    KarmaRegionArena.clear();
                    disposeIndirectBuffer();
                }
                scheduleWorldReload();
            }
        }
    }

    /**
     * Normalizes 6 Gribb-Hartmann frustum planes (24 floats: a, b, c, d per plane) in place.
     * Any {@code NaN}, {@code Infinity}, or degenerate (zero-length) plane is replaced with
     * {@code (0, 0, 0, 1)} so it conservatively passes all boxes instead of culling the world.
     */
    public static void normalizeFrustumPlanes(float[] planes24) {
        if (planes24 == null || planes24.length < 24) {
            return;
        }
        for (int i = 0; i < 24; i += 4) {
            float a = planes24[i];
            float b = planes24[i + 1];
            float c = planes24[i + 2];
            float d = planes24[i + 3];
            if (!Float.isFinite(a) || !Float.isFinite(b) || !Float.isFinite(c) || !Float.isFinite(d)) {
                planes24[i] = 0.0f;
                planes24[i + 1] = 0.0f;
                planes24[i + 2] = 0.0f;
                planes24[i + 3] = 1.0f;
                continue;
            }
            float lenSq = a * a + b * b + c * c;
            if (!Float.isFinite(lenSq) || lenSq <= 1e-12f) {
                planes24[i] = 0.0f;
                planes24[i + 1] = 0.0f;
                planes24[i + 2] = 0.0f;
                planes24[i + 3] = 1.0f;
            } else {
                float inv = 1.0f / (float) Math.sqrt(lenSq);
                planes24[i] = a * inv;
                planes24[i + 1] = b * inv;
                planes24[i + 2] = c * inv;
                planes24[i + 3] = d * inv;
            }
        }
    }

    /**
     * Batch frustum-culls {@code count} axis-aligned bounding boxes (6 floats per box:
     * {@code minX, minY, minZ, maxX, maxY, maxZ}) against 6 frustum planes matching
     * {@code Frustum.extractPlanes(planes24)}.
     *
     * <p>Degenerate or {@code NaN}/{@code Infinity} planes and boxes are treated conservatively
     * as visible so they can never cause missing chunks.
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

        boolean allPlanesFinite = true;
        for (int i = 0; i < 24; i++) {
            if (!Float.isFinite(planes24[i])) {
                allPlanesFinite = false;
                break;
            }
        }
        if (!allPlanesFinite) {
            for (int i = 0; i < n; i++) {
                outVisible[i] = (byte) 1;
            }
            return n;
        }

        if (n >= 1024 && KarmaRustRuntime.isLoaded()) {
            try {
                // Note: KarmaRustRuntime.frustumCullBatch takes (boxes, planes, out, count).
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
            if (Float.isFinite(minX) && Float.isFinite(minY) && Float.isFinite(minZ)
                    && Float.isFinite(maxX) && Float.isFinite(maxY) && Float.isFinite(maxZ)) {
                for (int p = 0; p < 24; p += 4) {
                    float a = planes24[p];
                    float b = planes24[p + 1];
                    float c = planes24[p + 2];
                    float d = planes24[p + 3];
                    float px = a >= 0.0f ? maxX : minX;
                    float py = b >= 0.0f ? maxY : minY;
                    float pz = c >= 0.0f ? maxZ : minZ;
                    if (a * px + b * py + c * pz + d < 0.0f) {
                        inside = false;
                        break;
                    }
                }
            }
            outVisible[i] = inside ? (byte) 1 : (byte) 0;
            if (inside) {
                visible++;
            }
        }
        return visible;
    }

    /** Writes one 20-byte {@code DrawElementsIndirectCommand} into a direct native-order buffer. */
    public static void putIndirectCommand(ByteBuffer out, int indexCount, int firstIndex, int baseVertex, int baseInstance) {
        out.putInt(indexCount);
        out.putInt(1); // instanceCount
        out.putInt(firstIndex);
        out.putInt(baseVertex);
        out.putInt(baseInstance);
    }

    static int indirectCommandBufferId() {
        return indirectCmdBuffer;
    }

    /**
     * Uploads {@code drawCount} tightly packed 20-byte {@code DrawElementsIndirectCommand} entries
     * once per layer, using buffer orphaning to avoid GPU stalls while preserving the caller's
     * {@code GL_DRAW_INDIRECT_BUFFER_BINDING}.
     */
    public static boolean uploadIndirectCommands(ByteBuffer commands, int drawCount) {
        return uploadIndirectCommands(commands, drawCount, true);
    }

    static boolean uploadIndirectCommands(ByteBuffer commands, int drawCount, boolean checkGlError) {
        if (!isActive() || !KarmaRenderCapabilities.supportsMultiDrawIndirect() || drawCount <= 0 || commands == null) {
            return false;
        }
        long neededLong = (long) drawCount * INDIRECT_CMD_BYTES;
        if (neededLong > Integer.MAX_VALUE || commands.remaining() < (int) neededLong) {
            return false;
        }
        int needed = (int) neededLong;
        int prevIndirect = GL11.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING);
        try {
            if (checkGlError) {
                int guard = 0;
                while (GL11.glGetError() != GL11.GL_NO_ERROR && ++guard < 32) {}
            }
            if (indirectCmdBuffer == 0) {
                indirectCmdBuffer = GL15.glGenBuffers();
                if (indirectCmdBuffer == 0) {
                    triggerFallback("indirectUpload: glGenBuffers returned 0");
                    return false;
                }
            }
            GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, indirectCmdBuffer);
            if (needed > indirectCmdCapacityBytes) {
                int newCap = Math.max(needed, Math.min(Integer.MAX_VALUE / 2, indirectCmdCapacityBytes) * 2);
                if (newCap < 4096) newCap = 4096;
                GL15.glBufferData(GL40.GL_DRAW_INDIRECT_BUFFER, (long) newCap, GL15.GL_STREAM_DRAW);
                indirectCmdCapacityBytes = newCap;
            } else {
                GL15.glBufferData(GL40.GL_DRAW_INDIRECT_BUFFER, (long) indirectCmdCapacityBytes, GL15.GL_STREAM_DRAW);
            }
            int prevLimit = commands.limit();
            commands.limit(commands.position() + needed);
            try {
                GL15.glBufferSubData(GL40.GL_DRAW_INDIRECT_BUFFER, 0L, commands);
            } finally {
                commands.limit(prevLimit);
            }
            if (checkGlError) {
                int err = GL11.glGetError();
                if (err != GL11.GL_NO_ERROR) {
                    triggerFallback("GL error " + glErrorName(err) + " during indirectUpload");
                    return false;
                }
            }
            return true;
        } catch (Throwable t) {
            triggerFallback("uploadIndirectCommands failed", t);
            return false;
        } finally {
            GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, prevIndirect);
        }
    }

    /**
     * Issues {@code glMultiDrawElementsIndirect} using canonical {@code stride = 0} (tightly packed
     * 20-byte structs). Caller must already have {@code indirectCmdBuffer} bound to
     * {@code GL_DRAW_INDIRECT_BUFFER} and a valid VAO + EBO bound.
     */
    static boolean issueBoundMultiDrawElementsIndirect(int mode, int indexType, long offsetBytes, int drawCount) {
        if (drawCount <= 0 || offsetBytes < 0L) {
            return false;
        }
        try {
            if (KarmaRenderCapabilities.useCoreOpenGL43()) {
                GL43.glMultiDrawElementsIndirect(mode, indexType, offsetBytes, drawCount, 0);
            } else if (KarmaRenderCapabilities.useArbMultiDrawIndirect()) {
                ARBMultiDrawIndirect.glMultiDrawElementsIndirect(mode, indexType, offsetBytes, drawCount, 0);
            } else {
                return false;
            }
            return true;
        } catch (Throwable t) {
            triggerFallback("glMultiDrawElementsIndirect failed", t);
            return false;
        }
    }

    /**
     * Convenience wrapper that binds {@code indirectCmdBuffer}, issues
     * {@code glMultiDrawElementsIndirect} with {@code stride = 0}, and restores the previous binding.
     */
    public static boolean multiDrawElementsIndirect(int mode, int indexType, int drawCount) {
        if (!isActive() || !KarmaRenderCapabilities.supportsMultiDrawIndirect() || indirectCmdBuffer == 0 || drawCount <= 0) {
            return false;
        }
        int prevIndirect = GL11.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING);
        try {
            GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, indirectCmdBuffer);
            if (!issueBoundMultiDrawElementsIndirect(mode, indexType, 0L, drawCount)) {
                return false;
            }
            int err = GL11.glGetError();
            if (err != GL11.GL_NO_ERROR) {
                triggerFallback("GL error " + glErrorName(err) + " during multiDrawElementsIndirect");
                return false;
            }
            return true;
        } finally {
            GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, prevIndirect);
        }
    }

    public static void triggerFallback(String reason) {
        triggerFallback(reason, null);
    }

    public static void triggerFallback(String reason, Throwable t) {
        if (!fallbackTriggered) {
            fallbackTriggered = true;
            if (t != null) {
                LOGGER.warn("KarmaTerrain: {} ({}), falling back to vanilla renderer for this session", reason, t.toString());
            } else {
                LOGGER.warn("KarmaTerrain: {}, falling back to vanilla renderer for this session", reason);
            }
            if (RenderSystem.isOnRenderThread()) {
                KarmaRegionArena.dispose();
                disposeIndirectBuffer();
            } else {
                RenderSystem.recordRenderCall(() -> {
                    KarmaRegionArena.dispose();
                    disposeIndirectBuffer();
                });
            }
            scheduleWorldReload();
        }
    }

    private static void scheduleWorldReload() {
        if (rebuildPending) {
            return;
        }
        rebuildPending = true;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) {
                rebuildPending = false;
                return;
            }
            mc.execute(() -> {
                rebuildPending = false;
                if (mc.levelRenderer != null) {
                    mc.levelRenderer.allChanged();
                }
            });
        } catch (Throwable ignored) {
            rebuildPending = false;
        }
    }

    private static void disposeIndirectBuffer() {
        if (indirectCmdBuffer != 0) {
            if (RenderSystem.isOnRenderThread()) {
                try { GlStateManager._glDeleteBuffers(indirectCmdBuffer); } catch (Throwable ignored) {}
            }
            indirectCmdBuffer = 0;
            indirectCmdCapacityBytes = 0;
        }
    }

    public static void dispose() {
        KarmaRegionArena.dispose();
        disposeIndirectBuffer();
    }

    static String glErrorName(int err) {
        return switch (err) {
            case GL11.GL_NO_ERROR -> "GL_NO_ERROR (0)";
            case GL11.GL_INVALID_ENUM -> "GL_INVALID_ENUM (1280)";
            case GL11.GL_INVALID_VALUE -> "GL_INVALID_VALUE (1281)";
            case GL11.GL_INVALID_OPERATION -> "GL_INVALID_OPERATION (1282)";
            case GL11.GL_STACK_OVERFLOW -> "GL_STACK_OVERFLOW (1283)";
            case GL11.GL_STACK_UNDERFLOW -> "GL_STACK_UNDERFLOW (1284)";
            case GL11.GL_OUT_OF_MEMORY -> "GL_OUT_OF_MEMORY (1285)";
            case GL30.GL_INVALID_FRAMEBUFFER_OPERATION -> "GL_INVALID_FRAMEBUFFER_OPERATION (1286)";
            default -> "GL_ERROR (" + err + ")";
        };
    }
}
