package net.neoforged.neoforge.client.render;

import java.util.Locale;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.internal.KarmaBetaConfig;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GLCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Detects GPU capability tier for KarmaNeoForge's Nvidium-inspired terrain renderer.
 * Unlike MCRcortex/nvidium (which strictly requires 6 NVIDIA-only extensions),
 * Karma classifies every GPU into a safe tier so older hardware still receives
 * CPU batch frustum culling while newer GPUs unlock MDI, AZDO, and mesh shaders.
 *
 * Controlled via config/karma-experimental.properties: nvidiumEnabled=true|false
 */
public final class KarmaRenderCapabilities {
    private static final Logger LOGGER = LoggerFactory.getLogger("KarmaTerrain");

    public enum Tier {
        DISABLED("Disabled"),
        EXTERNAL_MOD("External renderer"),
        TIER_0_LEGACY("Legacy GL 3.2+ (Batch Cull)"),
        TIER_1_MDI("GL 4.3+ (MDI + Compute)"),
        TIER_2_AZDO("GL 4.5+ (AZDO + Hi-Z)"),
        TIER_3_MESH("Mesh Shader (Nvidium-class)");

        public final String displayName;

        Tier(String displayName) {
            this.displayName = displayName;
        }
    }

    private static volatile boolean initialized = false;
    private static volatile Tier tier = Tier.DISABLED;
    private static volatile String rendererName = "unknown";
    private static volatile String glVersionString = "unknown";
    private static volatile boolean nvMeshShader = false;
    private static volatile boolean extMeshShader = false;
    private static volatile boolean sparseBuffer = false;
    private static volatile boolean multiDrawIndirect = false;
    private static volatile boolean bufferStorage = false;
    private static volatile boolean computeShader = false;
    private static volatile boolean directStateAccess = false;
    private static volatile String blockingMod = null;

    private KarmaRenderCapabilities() {}

    private static final String[] CONFLICTING_MODS = {
        "nvidium", "sodium", "embeddium", "rubidium", "iris", "oculus", "indium", "vulkanmod"
    };
    private static volatile boolean bootEnabled = true;

    public static synchronized Tier detect() {
        if (initialized) {
            return tier;
        }
        initialized = true;
        bootEnabled = KarmaBetaConfig.isNvidiumEnabled();

        if (!bootEnabled) {
            tier = Tier.DISABLED;
            LOGGER.info("KarmaTerrain: disabled by config (nvidiumEnabled=false in karma-experimental.properties)");
            return tier;
        }

        blockingMod = findConflictingTerrainMod();
        if (blockingMod != null) {
            tier = Tier.EXTERNAL_MOD;
            LOGGER.info("KarmaTerrain: yielding to external terrain renderer mod '{}'", blockingMod);
            return tier;
        }

        try {
            GLCapabilities cap = GL.getCapabilities();
            rendererName = safeString(GL11.glGetString(GL11.GL_RENDERER));
            glVersionString = safeString(GL11.glGetString(GL11.GL_VERSION));
            String lowerOs = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            boolean isMac = lowerOs.contains("mac");

            boolean drawIndirect = cap.OpenGL40 || cap.GL_ARB_draw_indirect;
            multiDrawIndirect = cap.OpenGL43 || (drawIndirect && cap.GL_ARB_multi_draw_indirect);
            computeShader = cap.OpenGL43 || cap.GL_ARB_compute_shader;
            boolean ssbo = cap.OpenGL43 || cap.GL_ARB_shader_storage_buffer_object;
            bufferStorage = cap.OpenGL44 || cap.GL_ARB_buffer_storage;
            directStateAccess = cap.OpenGL45 || cap.GL_ARB_direct_state_access;
            sparseBuffer = cap.GL_ARB_sparse_buffer;
            nvMeshShader = cap.GL_NV_mesh_shader
                    && cap.GL_NV_uniform_buffer_unified_memory
                    && cap.GL_NV_vertex_buffer_unified_memory
                    && cap.GL_NV_representative_fragment_test
                    && cap.GL_ARB_sparse_buffer
                    && cap.GL_NV_bindless_multi_draw_indirect;
            extMeshShader = hasGlExtension("GL_EXT_mesh_shader");

            if (isMac) {
                tier = Tier.TIER_0_LEGACY;
            } else if (nvMeshShader && bufferStorage && computeShader) {
                tier = Tier.TIER_3_MESH;
            } else if (bufferStorage && directStateAccess && multiDrawIndirect && computeShader && ssbo) {
                tier = Tier.TIER_2_AZDO;
            } else if (multiDrawIndirect && computeShader && ssbo) {
                tier = Tier.TIER_1_MDI;
            } else {
                tier = Tier.TIER_0_LEGACY;
            }

            LOGGER.info(
                    "KarmaTerrain: detected={} (active: Batch Cull) | GPU='{}' | GL='{}' | MDI={} Compute={} Storage={} DSA={} Sparse={} NvMesh={} ExtMesh={}",
                    tier.displayName,
                    rendererName,
                    glVersionString,
                    multiDrawIndirect,
                    computeShader,
                    bufferStorage,
                    directStateAccess,
                    sparseBuffer,
                    nvMeshShader,
                    extMeshShader
            );
        } catch (Throwable t) {
            tier = Tier.TIER_0_LEGACY;
            LOGGER.warn("KarmaTerrain: capability probe failed, falling back to TIER_0_LEGACY: {}", t.toString());
        }
        return tier;
    }

    /**
     * Re-checks loaded terrain mods after ModList is populated (Window.<init> runs before ModList.of).
     */
    public static synchronized void recheckConflictingMods() {
        if (!initialized || tier == Tier.DISABLED) {
            return;
        }
        String found = findConflictingTerrainMod();
        if (found != null) {
            if (!found.equals(blockingMod)) {
                blockingMod = found;
                tier = Tier.EXTERNAL_MOD;
                LOGGER.info("KarmaTerrain: yielding to external terrain renderer mod '{}'", found);
            }
        }
    }

    private static String findConflictingTerrainMod() {
        try {
            ModList mods = ModList.get();
            if (mods != null) {
                for (String id : CONFLICTING_MODS) {
                    if (mods.isLoaded(id)) {
                        return id;
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            net.neoforged.fml.loading.LoadingModList loading = net.neoforged.fml.loading.LoadingModList.get();
            if (loading != null) {
                for (String id : CONFLICTING_MODS) {
                    if (loading.getModFileById(id) != null) {
                        return id;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static boolean wasEnabledAtBoot() {
        return bootEnabled;
    }

    private static boolean hasGlExtension(String name) {
        try {
            int count = GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_NUM_EXTENSIONS);
            for (int i = 0; i < count; i++) {
                String ext = org.lwjgl.opengl.GL30.glGetStringi(GL11.GL_EXTENSIONS, i);
                if (name.equals(ext)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static String safeString(String s) {
        return s == null ? "unknown" : s;
    }

    public static Tier activeTier() {
        return initialized ? tier : Tier.DISABLED;
    }

    public static boolean isEnabled() {
        Tier t = activeTier();
        return t != Tier.DISABLED && t != Tier.EXTERNAL_MOD;
    }

    public static boolean supportsMeshShaders() {
        return nvMeshShader || extMeshShader;
    }

    public static boolean supportsMultiDrawIndirect() {
        return multiDrawIndirect;
    }

    public static boolean supportsPersistentStaging() {
        return bufferStorage;
    }

    public static boolean supportsComputeCulling() {
        return computeShader;
    }

    public static boolean supportsDirectStateAccess() {
        return directStateAccess;
    }

    public static String statusLabel() {
        if (!initialized) {
            return KarmaBetaConfig.isNvidiumEnabled() ? "§7Pending init" : "§7Off";
        }
        if (KarmaBetaConfig.isNvidiumEnabled() != bootEnabled) {
            return "§eRestart required";
        }
        if (!bootEnabled) {
            return "§7Off";
        }
        if (blockingMod != null) {
            return "§eYield (" + blockingMod + ")";
        }
        return switch (tier) {
            case TIER_3_MESH -> "§aBatch Cull (NV Mesh ready)";
            case TIER_2_AZDO -> "§bBatch Cull (GL 4.5 ready)";
            case TIER_1_MDI -> "§bBatch Cull (GL 4.3 ready)";
            case TIER_0_LEGACY -> "§fBatch Cull (GL 3.2)";
            default -> "§7" + tier.displayName;
        };
    }
}
