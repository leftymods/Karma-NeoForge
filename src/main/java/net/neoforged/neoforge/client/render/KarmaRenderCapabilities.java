package net.neoforged.neoforge.client.render;

import java.util.Locale;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.LoadingModList;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Detects real GPU capabilities and driver quirks for KarmaNeoForge's Nvidium-inspired
 * region-batched terrain backend.
 *
 * <p>Hardware tiers:
 * <ul>
 *   <li>{@link Tier#OFF} — disabled, yielding to a conflicting terrain mod, fallback tripped, or GL &lt; 3.2.</li>
 *   <li>{@link Tier#TIER_0_BASE_VERTEX} — GL 3.2+ {@code glMultiDrawElementsBaseVertex} (default on Intel UHD &amp; macOS).</li>
 *   <li>{@link Tier#TIER_1_MDI} — GL 4.3+ or GL 4.0 + {@code ARB_draw_indirect} + {@code ARB_multi_draw_indirect}.</li>
 *   <li>{@link Tier#TIER_2_AZDO} — GL 4.5+ or GL 4.4 + {@code ARB_buffer_storage} + {@code ARB_direct_state_access}
 *       with persistent-coherent staging ring and fence sync.</li>
 *   <li>{@link Tier#TIER_3_NV_MESH} — all 6 NVIDIA extensions required by MCRcortex/nvidium are present.
 *       Until a dedicated GLSL mesh-shader pass is implemented, execution uses the verified Tier 2/1/0 path
 *       and reports {@code NV Mesh Ready -> AZDO} (or MDI/BaseVertex) honestly.</li>
 * </ul>
 *
 * <p>Testing override: {@code -Dkarma.nvidium.tier=0|1|2} (clamped to actual context support).
 */
public final class KarmaRenderCapabilities {
    private static final Logger LOGGER = LoggerFactory.getLogger("KarmaTerrain");
    private static final String TIER_OVERRIDE_PROP = "karma.nvidium.tier";
    private static final String[] CONFLICTING_MODS = {
        "nvidium", "sodium", "embeddium", "rubidium", "iris", "oculus", "indium", "vulkanmod"
    };

    public enum Tier {
        OFF("Off"),
        TIER_0_BASE_VERTEX("BaseVertex (GL 3.2+)"),
        TIER_1_MDI("MDI (GL 4.3+)"),
        TIER_2_AZDO("AZDO (GL 4.5+)"),
        TIER_3_NV_MESH("NV Mesh Ready");

        public final String displayName;

        Tier(String displayName) {
            this.displayName = displayName;
        }
    }

    private static volatile boolean initialized = false;
    private static volatile Tier hardwareTier = Tier.OFF;
    private static volatile Tier execTier = Tier.OFF;
    private static volatile String rendererName = "unknown";
    private static volatile String vendorName = "unknown";
    private static volatile String glVersionString = "unknown";
    private static volatile boolean isIntelGpu = false;
    private static volatile boolean isMacOs = false;
    private static volatile boolean coreOpenGL43 = false;
    private static volatile boolean coreOpenGL44 = false;
    private static volatile boolean coreOpenGL45 = false;
    private static volatile boolean baseVertexSupported = false;
    private static volatile boolean multiDrawIndirectSupported = false;
    private static volatile boolean arbMultiDrawIndirect = false;
    private static volatile boolean bufferStorageSupported = false;
    private static volatile boolean arbBufferStorage = false;
    private static volatile boolean directStateAccessSupported = false;
    private static volatile boolean arbDirectStateAccess = false;
    private static volatile boolean memoryBarrierSupported = false;
    private static volatile boolean computeShaderSupported = false;
    private static volatile boolean sparseBufferSupported = false;
    private static volatile boolean nvMeshExtensionsPresent = false;
    private static volatile boolean extMeshShaderPresent = false;
    private static volatile String blockingMod = null;
    private static volatile Integer tierOverride = null;

    private KarmaRenderCapabilities() {}

    /**
     * Probes the current OpenGL context once. Safe to call even while the backend is toggled off
     * so live enabling requires no restart.
     */
    public static synchronized Tier detect() {
        if (initialized) {
            return activeTier();
        }
        initialized = true;
        blockingMod = findConflictingTerrainMod();
        tierOverride = parseTierOverride();

        try {
            GLCapabilities cap = GL.getCapabilities();
            vendorName = safeString(GL11.glGetString(GL11.GL_VENDOR));
            rendererName = safeString(GL11.glGetString(GL11.GL_RENDERER));
            glVersionString = safeString(GL11.glGetString(GL11.GL_VERSION));
            String lowerOs = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            String lowerVendor = vendorName.toLowerCase(Locale.ROOT);
            String lowerRenderer = rendererName.toLowerCase(Locale.ROOT);
            isMacOs = lowerOs.contains("mac");
            isIntelGpu = lowerVendor.contains("intel") || lowerRenderer.contains("intel");

            baseVertexSupported = cap.OpenGL32 || cap.GL_ARB_draw_elements_base_vertex;
            coreOpenGL43 = cap.OpenGL43;
            coreOpenGL44 = cap.OpenGL44;
            coreOpenGL45 = cap.OpenGL45;

            boolean drawIndirect = cap.OpenGL40 || cap.GL_ARB_draw_indirect;
            arbMultiDrawIndirect = !coreOpenGL43 && drawIndirect && cap.GL_ARB_multi_draw_indirect;
            multiDrawIndirectSupported = coreOpenGL43 || arbMultiDrawIndirect;

            memoryBarrierSupported = cap.OpenGL42;
            computeShaderSupported = cap.OpenGL43 || cap.GL_ARB_compute_shader;

            arbBufferStorage = !coreOpenGL44 && cap.GL_ARB_buffer_storage;
            bufferStorageSupported = coreOpenGL44 || arbBufferStorage;

            arbDirectStateAccess = !coreOpenGL45 && cap.GL_ARB_direct_state_access;
            directStateAccessSupported = coreOpenGL45 || arbDirectStateAccess;

            sparseBufferSupported = cap.GL_ARB_sparse_buffer;
            nvMeshExtensionsPresent = cap.GL_NV_mesh_shader
                    && cap.GL_NV_uniform_buffer_unified_memory
                    && cap.GL_NV_vertex_buffer_unified_memory
                    && cap.GL_NV_representative_fragment_test
                    && cap.GL_ARB_sparse_buffer
                    && cap.GL_NV_bindless_multi_draw_indirect;
            extMeshShaderPresent = hasGlExtension("GL_EXT_mesh_shader");

            boolean canAzdo = bufferStorageSupported
                    && directStateAccessSupported
                    && multiDrawIndirectSupported
                    && memoryBarrierSupported;

            if (!baseVertexSupported) {
                hardwareTier = Tier.OFF;
                execTier = Tier.OFF;
            } else if (nvMeshExtensionsPresent) {
                hardwareTier = Tier.TIER_3_NV_MESH;
                execTier = canAzdo ? Tier.TIER_2_AZDO : (multiDrawIndirectSupported ? Tier.TIER_1_MDI : Tier.TIER_0_BASE_VERTEX);
            } else if (canAzdo) {
                hardwareTier = Tier.TIER_2_AZDO;
                execTier = Tier.TIER_2_AZDO;
            } else if (multiDrawIndirectSupported) {
                hardwareTier = Tier.TIER_1_MDI;
                execTier = Tier.TIER_1_MDI;
            } else {
                hardwareTier = Tier.TIER_0_BASE_VERTEX;
                execTier = Tier.TIER_0_BASE_VERTEX;
            }

            // Driver quirk safety: macOS and Intel Windows ICD (e.g. ig9icd64.dll 31.0.101.2141)
            // default to rock-solid GL 3.2 glMultiDrawElementsBaseVertex unless explicitly overridden.
            if (execTier != Tier.OFF && (isMacOs || isIntelGpu) && tierOverride == null) {
                execTier = Tier.TIER_0_BASE_VERTEX;
            }

            // Apply optional -Dkarma.nvidium.tier=0|1|2 override, clamped to real context support.
            if (tierOverride != null && baseVertexSupported) {
                execTier = switch (tierOverride) {
                    case 0 -> Tier.TIER_0_BASE_VERTEX;
                    case 1 -> multiDrawIndirectSupported ? Tier.TIER_1_MDI : Tier.TIER_0_BASE_VERTEX;
                    case 2 -> canAzdo ? Tier.TIER_2_AZDO
                            : (multiDrawIndirectSupported ? Tier.TIER_1_MDI : Tier.TIER_0_BASE_VERTEX);
                    default -> execTier;
                };
            }

            if (blockingMod != null) {
                LOGGER.info(
                        "KarmaTerrain: detected hardware={} exec={} but yielding to external terrain mod '{}' | Vendor='{}' GPU='{}' GL='{}'",
                        hardwareTier.displayName, execTier.displayName, blockingMod, vendorName, rendererName, glVersionString
                );
            } else {
                LOGGER.info(
                        "KarmaTerrain: hardware={} exec={} enabled={} | Vendor='{}' GPU='{}' GL='{}' | IntelSafe={} Mac={} Override={} | BaseVtx={} MDI={} (core43={}) Storage={} (core44={}) DSA={} (core45={}) MemBar={} Compute={} Sparse={} NvMesh={} ExtMesh={}",
                        hardwareTier.displayName,
                        execTier.displayName,
                        KarmaTerrainBackend.isEnabled(),
                        vendorName,
                        rendererName,
                        glVersionString,
                        isIntelGpu,
                        isMacOs,
                        tierOverride,
                        baseVertexSupported,
                        multiDrawIndirectSupported,
                        coreOpenGL43,
                        bufferStorageSupported,
                        coreOpenGL44,
                        directStateAccessSupported,
                        coreOpenGL45,
                        memoryBarrierSupported,
                        computeShaderSupported,
                        sparseBufferSupported,
                        nvMeshExtensionsPresent,
                        extMeshShaderPresent
                );
            }
        } catch (Throwable t) {
            hardwareTier = Tier.OFF;
            execTier = Tier.OFF;
            LOGGER.warn("KarmaTerrain: capability probe failed, disabling terrain backend: {}", t.toString());
        }
        return activeTier();
    }

    /**
     * Re-checks loaded terrain mods after {@link ModList} finishes populating
     * ({@code Window.<init>} executes before {@code ModList.of}).
     */
    public static synchronized void recheckConflictingMods() {
        String found = findConflictingTerrainMod();
        if (found != null && !found.equals(blockingMod)) {
            blockingMod = found;
            LOGGER.info("KarmaTerrain: yielding to external terrain renderer mod '{}'", found);
            KarmaRegionArena.clearIfOnRenderThread();
        }
    }

    private static Integer parseTierOverride() {
        String raw = System.getProperty(TIER_OVERRIDE_PROP);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        raw = raw.trim();
        return switch (raw) {
            case "0" -> 0;
            case "1" -> 1;
            case "2" -> 2;
            default -> {
                LOGGER.warn("KarmaTerrain: ignoring invalid -D{}='{}' (expected 0, 1, or 2)", TIER_OVERRIDE_PROP, raw);
                yield null;
            }
        };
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
            LoadingModList loading = LoadingModList.get();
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

    private static boolean hasGlExtension(String name) {
        try {
            int count = GL11.glGetInteger(GL30.GL_NUM_EXTENSIONS);
            for (int i = 0; i < count; i++) {
                String ext = GL30.glGetStringi(GL11.GL_EXTENSIONS, i);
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

    public static boolean isInitialized() {
        return initialized;
    }

    /** Highest tier supported by the GPU/driver hardware (ignores runtime toggle and fallback). */
    public static Tier hardwareTier() {
        return initialized ? hardwareTier : Tier.OFF;
    }

    /**
     * Execution tier selected after driver-quirk safety rules and {@code -Dkarma.nvidium.tier}
     * override (ignores runtime toggle).
     */
    public static Tier executionTier() {
        return initialized ? execTier : Tier.OFF;
    }

    /** Active tier currently executing, or {@link Tier#OFF} if disabled/blocked/fallback-tripped. */
    public static Tier activeTier() {
        if (!initialized || blockingMod != null || KarmaTerrainBackend.wasFallbackTripped() || !KarmaTerrainBackend.isEnabled()) {
            return Tier.OFF;
        }
        return execTier;
    }

    public static boolean isAvailable() {
        return initialized && blockingMod == null && execTier != Tier.OFF;
    }

    public static boolean isIntelGpu() {
        return isIntelGpu;
    }

    public static boolean isMacOs() {
        return isMacOs;
    }

    public static String vendorName() {
        return vendorName;
    }

    public static String rendererName() {
        return rendererName;
    }

    public static String glVersionString() {
        return glVersionString;
    }

    public static String blockingMod() {
        return blockingMod;
    }

    public static boolean supportsBaseVertex() {
        return baseVertexSupported;
    }

    public static boolean supportsMultiDrawIndirect() {
        Tier t = execTier;
        return multiDrawIndirectSupported && (t == Tier.TIER_1_MDI || t == Tier.TIER_2_AZDO);
    }

    public static boolean useCoreOpenGL43() {
        return coreOpenGL43;
    }

    public static boolean useArbMultiDrawIndirect() {
        return arbMultiDrawIndirect;
    }

    public static boolean supportsPersistentStaging() {
        return execTier == Tier.TIER_2_AZDO
                && bufferStorageSupported
                && directStateAccessSupported
                && memoryBarrierSupported;
    }

    public static boolean useCoreOpenGL44() {
        return coreOpenGL44;
    }

    public static boolean useCoreOpenGL45() {
        return coreOpenGL45;
    }

    public static boolean supportsDirectStateAccess() {
        return directStateAccessSupported;
    }

    public static boolean supportsComputeCulling() {
        return computeShaderSupported;
    }

    public static boolean supportsMeshShaders() {
        return nvMeshExtensionsPresent || extMeshShaderPresent;
    }

    public static boolean hasNvMeshExtensions() {
        return nvMeshExtensionsPresent;
    }

    public static String statusLabel() {
        if (!initialized) {
            return KarmaTerrainBackend.isEnabled() ? "§7Pending init" : "§7Off";
        }
        if (KarmaTerrainBackend.wasFallbackTripped()) {
            return "§cFallback (vanilla)";
        }
        if (blockingMod != null) {
            return "§eYield (" + blockingMod + ")";
        }
        if (!KarmaTerrainBackend.isEnabled()) {
            return "§7Off";
        }
        if (execTier == Tier.OFF) {
            return "§7Unsupported GL";
        }
        if (hardwareTier == Tier.TIER_3_NV_MESH) {
            return switch (execTier) {
                case TIER_2_AZDO -> "§aNV Mesh Ready -> AZDO";
                case TIER_1_MDI -> "§aNV Mesh Ready -> MDI";
                default -> "§aNV Mesh Ready -> BaseVertex";
            };
        }
        return switch (execTier) {
            case TIER_2_AZDO -> "§bAZDO (GL 4.5)";
            case TIER_1_MDI -> "§bMDI (GL 4.3)";
            case TIER_0_BASE_VERTEX -> isIntelGpu
                    ? "§fBaseVertex (GL 3.2, Intel safe)"
                    : "§fBaseVertex (GL 3.2)";
            default -> "§7Off";
        };
    }
}
