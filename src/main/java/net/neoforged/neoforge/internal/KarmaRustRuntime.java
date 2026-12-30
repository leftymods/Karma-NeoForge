package net.neoforged.neoforge.internal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional Rust native runtime bridge (karma_rt_rust.dll) controlled by customJavaEnabled
 * in config/karma-experimental.properties. Provides off-heap/hot-path helpers with full
 * pure-Java fallbacks so compatibility with Minecraft 1.21.1 and all mods is always preserved.
 */
public final class KarmaRustRuntime {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaRustRuntime.class);
    private static final String RESOURCE_PATH = "/native/karma_rt_rust.dll";
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static volatile boolean loaded = false;
    private static volatile Path extractedDll;

    private KarmaRustRuntime() {}

    public static void initialize(Path gameDir) {
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        if (!KarmaBetaConfig.isCustomJavaEnabled()) {
            LOGGER.info("KarmaRustRuntime disabled (customJavaEnabled=false)");
            return;
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("win")) {
            LOGGER.info("KarmaRustRuntime DLL skipped on non-Windows OS: {}", os);
            return;
        }
        try (InputStream in = KarmaRustRuntime.class.getResourceAsStream(RESOURCE_PATH)) {
            if (in == null) {
                LOGGER.warn("Embedded native library {} not found", RESOURCE_PATH);
                return;
            }
            Path nativeDir = gameDir.resolve("karma-native");
            Files.createDirectories(nativeDir);
            Path dll = nativeDir.resolve("karma_rt_rust.dll");
            Path tmp = Files.createTempFile(nativeDir, "karma-rt-", ".tmp");
            try {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                long newSize = Files.size(tmp);
                boolean needsReplace = !Files.isRegularFile(dll) || Files.size(dll) != newSize;
                if (needsReplace) {
                    try {
                        Files.move(tmp, dll, StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.nio.file.AccessDeniedException moveEx) {
                        if (!Files.isRegularFile(dll)) throw moveEx;
                        LOGGER.warn("karma_rt_rust.dll is locked by another process; reusing existing file");
                    }
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            System.load(dll.toAbsolutePath().toString());
            extractedDll = dll;
            loaded = true;
            LOGGER.info("Loaded KarmaRustRuntime native library: {} (v0x{})", dll, Integer.toHexString(nativeVersion()));
            runSelfCheck();
        } catch (UnsatisfiedLinkError | IOException e) {
            LOGGER.warn("Could not load karma_rt_rust.dll (falling back to pure Java): {}", e.toString());
        }
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static int nativeRuntimeVersion() {
        return loaded ? nativeVersion() : 0;
    }

    public static long nativeOffHeapBytes() {
        return loaded ? nativeUsedBytes() : 0L;
    }

    private static native int nativeVersion();
    private static native long nativeUsedBytes();
    private static native long nativeHash64(byte[] data);
    private static native int nativePackNibbles(byte[] src, byte[] dst, int count);
    private static native int nativeUnpackNibbles(byte[] src, byte[] dst, int pairs);
    private static native int nativeFrustumCullBatch(float[] boxes, float[] planes, byte[] out, int count);
    private static native void nativeSortLongs(long[] data, int count);
    private static native void nativeSortInts(int[] data, int count);
    private static native int nativeBatchDistanceSq(double[] coords, double[] out, int count, double ox, double oy, double oz);
    private static native boolean nativeSetEnv(String key, String value);

    public static Path getExtractedDll() {
        return extractedDll;
    }

    private static final int RUST_SORT_THRESHOLD = 4096;
    private static final int RUST_HASH_THRESHOLD = 4096;
    private static final int RUST_NIBBLE_THRESHOLD = 4096;
    private static final int RUST_FRUSTUM_THRESHOLD = 1024;
    private static final int RUST_DIST_THRESHOLD = 2048;

    /** Fast FNV-1a 64-bit hash — executes inside Rust via zero-copy JNI when loaded for large inputs. */
    public static long hash64(byte[] data) {
        if (data == null) return 0xcbf29ce484222325L;
        if (loaded && data.length >= RUST_HASH_THRESHOLD) {
            return nativeHash64(data);
        }
        long hash = 0xcbf29ce484222325L;
        for (byte b : data) {
            hash ^= (b & 0xFFL);
            hash *= 0x00000100000001b3L;
        }
        return hash;
    }

    /** Packs 4-bit chunk light values — executes inside Rust via zero-copy JNI when loaded for bulk layers. */
    public static int packNibbles(byte[] src, byte[] dst, int count) {
        if (src == null || dst == null || count <= 0 || src == dst) return 0;
        int pairs = Math.min(count / 2, Math.min(src.length / 2, dst.length));
        if (pairs <= 0) return 0;
        if (loaded && pairs * 2 >= RUST_NIBBLE_THRESHOLD) {
            return nativePackNibbles(src, dst, pairs * 2);
        }
        for (int i = 0; i < pairs; i++) {
            dst[i] = (byte) ((src[i * 2] & 0x0F) | ((src[i * 2 + 1] & 0x0F) << 4));
        }
        return pairs;
    }

    /**
     * Batch AABB frustum culling — executes inside Rust via zero-copy JNI when loaded for batches >= 1024.
     * boxes: 6 floats per box (minX,minY,minZ,maxX,maxY,maxZ); planes: 24 floats (6x nx,ny,nz,d).
     */
    public static int frustumCullBatch(float[] boxes, float[] planes, byte[] out, int count) {
        if (boxes == null || planes == null || out == null || count <= 0 || planes.length < 24) return 0;
        int n = Math.min(count, Math.min(boxes.length / 6, out.length));
        if (n <= 0) return 0;
        if (loaded && n >= RUST_FRUSTUM_THRESHOLD) {
            return nativeFrustumCullBatch(boxes, planes, out, n);
        }
        int visible = 0;
        for (int i = 0; i < n; i++) {
            int base = i * 6;
            float minX = boxes[base], minY = boxes[base + 1], minZ = boxes[base + 2];
            float maxX = boxes[base + 3], maxY = boxes[base + 4], maxZ = boxes[base + 5];
            boolean inside = true;
            for (int pl = 0; pl < 6; pl++) {
                int pb = pl * 4;
                float nx = planes[pb], ny = planes[pb + 1], nz = planes[pb + 2], d = planes[pb + 3];
                float px = nx >= 0.0f ? maxX : minX;
                float py = ny >= 0.0f ? maxY : minY;
                float pz = nz >= 0.0f ? maxZ : minZ;
                if (nx * px + ny * py + nz * pz + d < 0.0f) {
                    inside = false;
                    break;
                }
            }
            out[i] = (byte) (inside ? 1 : 0);
            if (inside) visible++;
        }
        return visible;
    }

    /** Unpacks 4-bit chunk light values — executes inside Rust via zero-copy JNI when loaded for bulk layers. */
    public static int unpackNibbles(byte[] src, byte[] dst, int pairs) {
        if (src == null || dst == null || pairs <= 0 || src == dst) return 0;
        int n = Math.min(pairs, Math.min(src.length, dst.length / 2));
        if (n <= 0) return 0;
        if (loaded && n * 2 >= RUST_NIBBLE_THRESHOLD) {
            return nativeUnpackNibbles(src, dst, n);
        }
        for (int i = 0; i < n; i++) {
            int b = src[i] & 0xFF;
            dst[i * 2] = (byte) (b & 0x0F);
            dst[i * 2 + 1] = (byte) ((b >>> 4) & 0x0F);
        }
        return n * 2;
    }

    /** In-place sort for packed BlockPos/ChunkPos/key lists — executes in Rust pdqsort when loaded. */
    public static void sortLongs(long[] data, int count) {
        if (data == null || count <= 1) return;
        int n = Math.min(count, data.length);
        if (loaded && n >= RUST_SORT_THRESHOLD) {
            nativeSortLongs(data, n);
            return;
        }
        java.util.Arrays.sort(data, 0, n);
    }

    /** In-place sort for palette/index lists — executes in Rust pdqsort when loaded. */
    public static void sortInts(int[] data, int count) {
        if (data == null || count <= 1) return;
        int n = Math.min(count, data.length);
        if (loaded && n >= RUST_SORT_THRESHOLD) {
            nativeSortInts(data, n);
            return;
        }
        java.util.Arrays.sort(data, 0, n);
    }

    /** Batch squared distance calculation — executes in Rust zero-copy JNI when loaded for batches >= 2048. */
    public static int batchDistanceSq(double[] coords, double[] out, int count, double ox, double oy, double oz) {
        if (coords == null || out == null || count <= 0 || coords == out) return 0;
        int n = Math.min(count, Math.min(coords.length / 3, out.length));
        if (n <= 0) return 0;
        if (loaded && n >= RUST_DIST_THRESHOLD) {
            return nativeBatchDistanceSq(coords, out, n, ox, oy, oz);
        }
        for (int i = 0; i < n; i++) {
            int base = i * 3;
            double dx = coords[base] - ox;
            double dy = coords[base + 1] - oy;
            double dz = coords[base + 2] - oz;
            out[i] = dx * dx + dy * dy + dz * dz;
        }
        return n;
    }

    /** Sets a process environment variable via Rust/Win32 when loaded (used by KarmaVulkanBackend). */
    public static boolean setEnvIfLoaded(String key, String value) {
        if (!loaded || key == null || value == null) return false;
        try {
            return nativeSetEnv(key, value);
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    private static void runSelfCheck() {
        try {
            byte[] src = new byte[512];
            byte[] packed = new byte[256];
            byte[] unpacked = new byte[512];
            for (int i = 0; i < src.length; i++) src[i] = (byte) (i & 15);
            int p = nativePackNibbles(src, packed, src.length);
            int u = nativeUnpackNibbles(packed, unpacked, p);
            long h = nativeHash64(src);
            int[] ia = {5, 1, 4, 2, 3};
            nativeSortInts(ia, ia.length);
            long[] la = {9L, 2L, 7L};
            nativeSortLongs(la, la.length);
            double[] coords = {1, 2, 3, 4, 5, 6};
            double[] dists = new double[2];
            nativeBatchDistanceSq(coords, dists, 2, 0, 0, 0);
            float[] boxes = {-1, -1, -1, 1, 1, 1};
            float[] planes = {1,0,0,10, -1,0,0,10, 0,1,0,10, 0,-1,0,10, 0,0,1,10, 0,0,-1,10};
            byte[] vis = new byte[1];
            int v = nativeFrustumCullBatch(boxes, planes, vis, 1);
            boolean ok = (p == 256 && u == 512 && unpacked[511] == 15 && ia[0] == 1 && la[0] == 2L && dists[0] == 14.0 && v == 1 && h != 0L);
            if (!ok) {
                LOGGER.warn("KarmaRustRuntime self-check mismatch; disabling native path");
                loaded = false;
            } else {
                LOGGER.info("KarmaRustRuntime self-check OK (hash/nibbles/sort/dist/frustum verified)");
            }
        } catch (UnsatisfiedLinkError e) {
            LOGGER.warn("KarmaRustRuntime self-check link error; disabling native path: {}", e.toString());
            loaded = false;
        }
    }

    public static String statusSummary() {
        return "KarmaRustRuntime: " + (loaded ? "активен (karma_rt_rust.dll)" : "выключен / Java fallback");
    }
}
