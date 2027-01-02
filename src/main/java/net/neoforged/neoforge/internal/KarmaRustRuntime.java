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

    public static synchronized void initialize(Path gameDir) {
        if (INITIALIZED.get()) {
            return;
        }
        INITIALIZED.set(true);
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
            Path marker = nativeDir.resolve("karma_rt_rust.dll.sha256");
            Path tmp = Files.createTempFile(nativeDir, "karma-rt-", ".tmp");
            try {
                String expectedStamp = copyAndDigest(in, tmp);
                boolean upToDate = false;
                if (Files.isRegularFile(dll)) {
                    String expectedSize = expectedStamp.substring(expectedStamp.indexOf(':') + 1);
                    if (Long.toString(Files.size(dll)).equals(expectedSize)) {
                        String cachedStamp = readMarker(marker);
                        if (expectedStamp.equals(cachedStamp)) {
                            upToDate = true;
                        } else if (expectedStamp.equals(digestFile(dll))) {
                            writeMarker(marker, expectedStamp);
                            upToDate = true;
                        }
                    }
                }
                if (!upToDate) {
                    try {
                        Files.move(tmp, dll, StandardCopyOption.REPLACE_EXISTING);
                        writeMarker(marker, expectedStamp);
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
            KarmaRustFfm.initialize(dll);
            boolean checkOk = runSelfCheck();
            loaded = checkOk;
            if (checkOk) {
                LOGGER.info("Loaded KarmaRustRuntime native library: {} (v0x{}, ffm={})",
                        dll, Integer.toHexString(nativeVersion()), KarmaRustFfm.isAvailable());
            }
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

    // Zero-GetPrimitiveArrayCritical address-based native entrypoints (v0.4.0)
    private static native boolean nativeMipmapHasTransparentAddr(long srcAddr, int width, int height);
    private static native int nativeMipmapRgba8Addr(long srcAddr, int srcW, int srcH, long dstAddr, int dstW, int dstH, boolean hasTransparent);
    private static native int nativeLz4CompressAddr(long srcAddr, int srcLen, long dstAddr, int dstCap);
    private static native int nativeLz4DecompressAddr(long srcAddr, int srcLen, long dstAddr, int dstCap);
    private static native int nativeZlibCompressAddr(long srcAddr, int srcLen, long dstAddr, int dstCap, int level);
    private static native int nativeZlibDecompressAddr(long srcAddr, int srcLen, long dstAddr, int dstCap);
    private static native long nativePngDecodeAddr(long srcAddr, int srcLen, long metaOutAddr);
    private static native void nativeFreeAddr(long ptr);

    public static boolean isFfmActive() {
        return KarmaRustFfm.isAvailable();
    }

    /** Zero-copy transparency check on off-heap RGBA8 pixels (FFM preferred, address-JNI fallback). */
    public static int mipmapHasTransparent(long srcAddr, int width, int height) {
        if (!loaded || srcAddr == 0L || width <= 0 || height <= 0) return -1;
        int ffm = KarmaRustFfm.mipmapHasTransparent(srcAddr, width, height);
        if (ffm >= 0) return ffm;
        try {
            return nativeMipmapHasTransparentAddr(srcAddr, width, height) ? 1 : 0;
        } catch (UnsatisfiedLinkError e) {
            return -1;
        }
    }

    /** Zero-copy gamma-correct RGBA8 mipmap downsample directly on NativeImage memory. */
    public static boolean mipmapRgba8(long srcAddr, int srcW, int srcH, long dstAddr, int dstW, int dstH, boolean hasTransparent) {
        if (!loaded || srcAddr == 0L || dstAddr == 0L || srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return false;
        int ffm = KarmaRustFfm.mipmapRgba8(srcAddr, srcW, srcH, dstAddr, dstW, dstH, hasTransparent);
        if (ffm > 0) return true;
        try {
            return nativeMipmapRgba8Addr(srcAddr, srcW, srcH, dstAddr, dstW, dstH, hasTransparent) > 0;
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    /** Raw LZ4 block compression over off-heap addresses (zero GetPrimitiveArrayCritical). */
    public static int lz4CompressDirect(long srcAddr, int srcLen, long dstAddr, int dstCap) {
        if (!loaded || srcAddr == 0L || dstAddr == 0L || srcLen <= 0 || dstCap <= 0) return 0;
        int ffm = KarmaRustFfm.lz4Compress(srcAddr, srcLen, dstAddr, dstCap);
        if (ffm >= 0) return ffm;
        try {
            return nativeLz4CompressAddr(srcAddr, srcLen, dstAddr, dstCap);
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /** Raw LZ4 block decompression over off-heap addresses (zero GetPrimitiveArrayCritical). */
    public static int lz4DecompressDirect(long srcAddr, int srcLen, long dstAddr, int dstCap) {
        if (!loaded || srcAddr == 0L || dstAddr == 0L || srcLen <= 0 || dstCap <= 0) return 0;
        int ffm = KarmaRustFfm.lz4Decompress(srcAddr, srcLen, dstAddr, dstCap);
        if (ffm >= 0) return ffm;
        try {
            return nativeLz4DecompressAddr(srcAddr, srcLen, dstAddr, dstCap);
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /** Zlib compression over off-heap addresses (compatible with RegionFileVersion.VERSION_DEFLATE). */
    public static int zlibCompressDirect(long srcAddr, int srcLen, long dstAddr, int dstCap, int level) {
        if (!loaded || srcAddr == 0L || dstAddr == 0L || srcLen <= 0 || dstCap <= 0) return 0;
        int ffm = KarmaRustFfm.zlibCompress(srcAddr, srcLen, dstAddr, dstCap, level);
        if (ffm >= 0) return ffm;
        try {
            return nativeZlibCompressAddr(srcAddr, srcLen, dstAddr, dstCap, level);
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /** Zlib decompression over off-heap addresses (compatible with RegionFileVersion.VERSION_DEFLATE). */
    public static int zlibDecompressDirect(long srcAddr, int srcLen, long dstAddr, int dstCap) {
        if (!loaded || srcAddr == 0L || dstAddr == 0L || srcLen <= 0 || dstCap <= 0) return 0;
        int ffm = KarmaRustFfm.zlibDecompress(srcAddr, srcLen, dstAddr, dstCap);
        if (ffm >= 0) return ffm;
        try {
            return nativeZlibDecompressAddr(srcAddr, srcLen, dstAddr, dstCap);
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /** Decodes PNG bytes from off-heap memory into a Rust off-heap RGBA8 buffer. Free with freeDirect(). */
    public static long pngDecodeDirect(long srcAddr, int srcLen, long metaOutAddr) {
        if (!loaded || srcAddr == 0L || srcLen <= 0 || metaOutAddr == 0L) return 0L;
        try {
            return nativePngDecodeAddr(srcAddr, srcLen, metaOutAddr);
        } catch (UnsatisfiedLinkError e) {
            return 0L;
        }
    }

    public static void freeDirect(long ptr) {
        if (!loaded || ptr == 0L) return;
        if (KarmaRustFfm.free(ptr)) return;
        try {
            nativeFreeAddr(ptr);
        } catch (UnsatisfiedLinkError ignored) {}
    }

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

    private static String copyAndDigest(InputStream in, Path dst) throws IOException {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            long total = 0L;
            try (java.io.OutputStream out = Files.newOutputStream(dst)) {
                int read;
                while ((read = in.read(buf)) != -1) {
                    md.update(buf, 0, read);
                    out.write(buf, 0, read);
                    total += read;
                }
            }
            return java.util.HexFormat.of().formatHex(md.digest()) + ":" + total;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static String digestFile(Path path) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            long total = 0L;
            try (InputStream in = Files.newInputStream(path)) {
                int read;
                while ((read = in.read(buf)) != -1) {
                    md.update(buf, 0, read);
                    total += read;
                }
            }
            return java.util.HexFormat.of().formatHex(md.digest()) + ":" + total;
        } catch (Exception e) {
            return "";
        }
    }

    private static String readMarker(Path marker) {
        try {
            if (Files.isRegularFile(marker)) {
                return Files.readString(marker, java.nio.charset.StandardCharsets.UTF_8).trim();
            }
        } catch (IOException ignored) {}
        return "";
    }

    private static void writeMarker(Path marker, String stamp) {
        try {
            Files.writeString(marker, stamp + "\n", java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException ignored) {}
    }

    private static boolean runSelfCheck() {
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

            // Verify v0.4.0 zero-pin address helpers (LZ4, Zlib, Mipmap)
            boolean v4Ok = false;
            long tmpIn = org.lwjgl.system.MemoryUtil.nmemAlloc(512);
            long tmpComp = org.lwjgl.system.MemoryUtil.nmemAlloc(1024);
            long tmpOut = org.lwjgl.system.MemoryUtil.nmemAlloc(512);
            try {
                if (tmpIn != 0L && tmpComp != 0L && tmpOut != 0L) {
                    for (int i = 0; i < 512; i++) {
                        org.lwjgl.system.MemoryUtil.memPutByte(tmpIn + i, (byte) ((i / 4) & 0xFF));
                    }
                    int lz4Len = nativeLz4CompressAddr(tmpIn, 512, tmpComp, 1024);
                    int lz4Dec = lz4Len > 0 ? nativeLz4DecompressAddr(tmpComp, lz4Len, tmpOut, 512) : 0;
                    boolean lz4Ok = lz4Dec == 512
                            && org.lwjgl.system.MemoryUtil.memGetByte(tmpOut + 500) == org.lwjgl.system.MemoryUtil.memGetByte(tmpIn + 500);

                    int zLen = nativeZlibCompressAddr(tmpIn, 512, tmpComp, 1024, 3);
                    int zDec = zLen > 0 ? nativeZlibDecompressAddr(tmpComp, zLen, tmpOut, 512) : 0;
                    boolean zOk = zDec == 512
                            && org.lwjgl.system.MemoryUtil.memGetByte(tmpOut + 500) == org.lwjgl.system.MemoryUtil.memGetByte(tmpIn + 500);

                    // 4x4 RGBA8 mipmap -> 2x2
                    for (int i = 0; i < 16; i++) {
                        org.lwjgl.system.MemoryUtil.memPutInt(tmpIn + i * 4L, 0xFF804020);
                    }
                    boolean transp = nativeMipmapHasTransparentAddr(tmpIn, 4, 4);
                    boolean mipOk = !transp && nativeMipmapRgba8Addr(tmpIn, 4, 4, tmpOut, 2, 2, false) > 0;
                    v4Ok = lz4Ok && zOk && mipOk;
                }
            } finally {
                if (tmpIn != 0L) org.lwjgl.system.MemoryUtil.nmemFree(tmpIn);
                if (tmpComp != 0L) org.lwjgl.system.MemoryUtil.nmemFree(tmpComp);
                if (tmpOut != 0L) org.lwjgl.system.MemoryUtil.nmemFree(tmpOut);
            }

            if (!ok || !v4Ok) {
                LOGGER.warn("KarmaRustRuntime self-check mismatch (core={}, v4={}); disabling native path", ok, v4Ok);
                return false;
            }
            LOGGER.info("KarmaRustRuntime self-check OK (hash/nibbles/sort/dist/frustum/lz4/zlib/mipmap verified, ffm={})",
                    KarmaRustFfm.isAvailable());
            return true;
        } catch (UnsatisfiedLinkError e) {
            LOGGER.warn("KarmaRustRuntime self-check link error; disabling native path: {}", e.toString());
            return false;
        }
    }

    public static String statusSummary() {
        if (!loaded) {
            return "KarmaRustRuntime: выключен / Java fallback";
        }
        return "KarmaRustRuntime: активен (karma_rt_rust.dll v0x"
                + Integer.toHexString(nativeRuntimeVersion())
                + (KarmaRustFfm.isAvailable() ? ", FFM" : ", addr-JNI") + ")";
    }
}
