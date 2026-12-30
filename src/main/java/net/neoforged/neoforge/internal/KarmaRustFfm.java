package net.neoforged.neoforge.internal;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional Project Panama Foreign Function & Memory (FFM / MemorySegment) bridge
 * for karma_rt_rust.dll. Uses zero GetPrimitiveArrayCritical calls.
 *
 * Loaded reflectively so this class compiles cleanly on standard JDK 21 without
 * --enable-preview, activates automatically on JDK 22+ (final FFM API) or JDK 21
 * with --enable-preview, and falls back gracefully to address-based JNI otherwise.
 */
final class KarmaRustFfm {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaRustFfm.class);

    private static volatile boolean available = false;
    private static MethodHandle mhMipmapHasTransparent;
    private static MethodHandle mhMipmapRgba8;
    private static MethodHandle mhLz4Compress;
    private static MethodHandle mhLz4Decompress;
    private static MethodHandle mhZlibCompress;
    private static MethodHandle mhZlibDecompress;
    private static MethodHandle mhFree;

    private KarmaRustFfm() {}

    static void initialize(Path dllPath) {
        if (dllPath == null) {
            return;
        }
        try {
            Class<?> linkerCls = Class.forName("java.lang.foreign.Linker");
            Class<?> arenaCls = Class.forName("java.lang.foreign.Arena");
            Class<?> lookupCls = Class.forName("java.lang.foreign.SymbolLookup");
            Class<?> fdCls = Class.forName("java.lang.foreign.FunctionDescriptor");
            Class<?> memLayoutCls = Class.forName("java.lang.foreign.MemoryLayout");
            Class<?> memSegCls = Class.forName("java.lang.foreign.MemorySegment");
            Class<?> vlCls = Class.forName("java.lang.foreign.ValueLayout");
            Class<?> optionCls = Class.forName("java.lang.foreign.Linker$Option");

            Object linker = linkerCls.getMethod("nativeLinker").invoke(null);
            Object arena = arenaCls.getMethod("global").invoke(null);
            Object lookup = lookupCls.getMethod("libraryLookup", Path.class, arenaCls)
                    .invoke(null, dllPath.toAbsolutePath(), arena);

            Object addressLayout = vlCls.getField("ADDRESS").get(null);
            Object jInt = vlCls.getField("JAVA_INT").get(null);
            Object jLong = vlCls.getField("JAVA_LONG").get(null);
            Object jByte = vlCls.getField("JAVA_BYTE").get(null);

            Object emptyOptions = Array.newInstance(optionCls, 0);
            Method findMethod = lookupCls.getMethod("find", String.class);
            Method downcallMethod = linkerCls.getMethod(
                    "downcallHandle",
                    memSegCls,
                    fdCls,
                    emptyOptions.getClass());
            Class<?> memLayoutArrayCls = Array.newInstance(memLayoutCls, 0).getClass();
            Method fdOf = fdCls.getMethod("of", memLayoutCls, memLayoutArrayCls);
            Method fdOfVoid = fdCls.getMethod("ofVoid", memLayoutArrayCls);

            // Adapt MemorySegment ADDRESS parameters to primitive long once at bind time
            // so hot-path calls use exact primitive invokeExact with zero wrapper overhead.
            MethodHandle ofAddress = MethodHandles.publicLookup().unreflect(
                    memSegCls.getMethod("ofAddress", long.class));

            mhMipmapHasTransparent = adaptAddressArgs(
                    bind(linker, findMethod, downcallMethod, fdOf, memLayoutCls, lookup, emptyOptions,
                            "karma_rt_mipmap_has_transparent", jByte, addressLayout, jInt, jInt),
                    ofAddress, 0);
            mhMipmapRgba8 = adaptAddressArgs(
                    bind(linker, findMethod, downcallMethod, fdOf, memLayoutCls, lookup, emptyOptions,
                            "karma_rt_mipmap_rgba8", jLong, addressLayout, jInt, jInt, addressLayout, jInt, jInt, jByte),
                    ofAddress, 0, 3);
            mhLz4Compress = adaptAddressArgs(
                    bind(linker, findMethod, downcallMethod, fdOf, memLayoutCls, lookup, emptyOptions,
                            "karma_rt_lz4_compress", jLong, addressLayout, jLong, addressLayout, jLong),
                    ofAddress, 0, 2);
            mhLz4Decompress = adaptAddressArgs(
                    bind(linker, findMethod, downcallMethod, fdOf, memLayoutCls, lookup, emptyOptions,
                            "karma_rt_lz4_decompress", jLong, addressLayout, jLong, addressLayout, jLong),
                    ofAddress, 0, 2);
            mhZlibCompress = adaptAddressArgs(
                    bind(linker, findMethod, downcallMethod, fdOf, memLayoutCls, lookup, emptyOptions,
                            "karma_rt_zlib_compress", jLong, addressLayout, jLong, addressLayout, jLong, jInt),
                    ofAddress, 0, 2);
            mhZlibDecompress = adaptAddressArgs(
                    bind(linker, findMethod, downcallMethod, fdOf, memLayoutCls, lookup, emptyOptions,
                            "karma_rt_zlib_decompress", jLong, addressLayout, jLong, addressLayout, jLong),
                    ofAddress, 0, 2);
            mhFree = adaptAddressArgs(
                    bindVoid(linker, findMethod, downcallMethod, fdOfVoid, memLayoutCls, lookup, emptyOptions,
                            "karma_rt_free", addressLayout),
                    ofAddress, 0);

            available = mhMipmapHasTransparent != null
                    && mhMipmapRgba8 != null
                    && mhLz4Compress != null
                    && mhLz4Decompress != null
                    && mhZlibCompress != null
                    && mhZlibDecompress != null
                    && mhFree != null;
            if (available) {
                LOGGER.info("KarmaRustFfm: Project Panama FFM/MemorySegment bridge ACTIVE (zero GetPrimitiveArrayCritical)");
            }
        } catch (Throwable t) {
            available = false;
            LOGGER.info("KarmaRustFfm: FFM unavailable on this JVM ({}); using zero-pin address-JNI", t.getClass().getSimpleName());
        }
    }

    private static MethodHandle adaptAddressArgs(MethodHandle handle, MethodHandle ofAddress, int... argIndices) {
        if (handle == null) {
            return null;
        }
        MethodHandle adapted = handle;
        for (int idx : argIndices) {
            adapted = MethodHandles.filterArguments(adapted, idx, ofAddress);
        }
        return adapted;
    }

    private static MethodHandle bind(
            Object linker,
            Method findMethod,
            Method downcallMethod,
            Method fdOf,
            Class<?> memLayoutCls,
            Object lookup,
            Object emptyOptions,
            String symbol,
            Object retLayout,
            Object... argLayouts) throws Exception {
        Optional<?> opt = (Optional<?>) findMethod.invoke(lookup, symbol);
        if (opt.isEmpty()) {
            return null;
        }
        Object layoutArr = Array.newInstance(memLayoutCls, argLayouts.length);
        for (int i = 0; i < argLayouts.length; i++) {
            Array.set(layoutArr, i, argLayouts[i]);
        }
        Object fd = fdOf.invoke(null, retLayout, layoutArr);
        return (MethodHandle) downcallMethod.invoke(linker, opt.get(), fd, emptyOptions);
    }

    private static MethodHandle bindVoid(
            Object linker,
            Method findMethod,
            Method downcallMethod,
            Method fdOfVoid,
            Class<?> memLayoutCls,
            Object lookup,
            Object emptyOptions,
            String symbol,
            Object... argLayouts) throws Exception {
        Optional<?> opt = (Optional<?>) findMethod.invoke(lookup, symbol);
        if (opt.isEmpty()) {
            return null;
        }
        Object layoutArr = Array.newInstance(memLayoutCls, argLayouts.length);
        for (int i = 0; i < argLayouts.length; i++) {
            Array.set(layoutArr, i, argLayouts[i]);
        }
        Object fd = fdOfVoid.invoke(null, layoutArr);
        return (MethodHandle) downcallMethod.invoke(linker, opt.get(), fd, emptyOptions);
    }

    static boolean isAvailable() {
        return available;
    }

    static int mipmapHasTransparent(long srcAddr, int w, int h) {
        if (!available) return -1;
        try {
            byte res = (byte) mhMipmapHasTransparent.invokeExact(srcAddr, w, h);
            return res & 0xFF;
        } catch (Throwable t) {
            return -1;
        }
    }

    static int mipmapRgba8(long srcAddr, int srcW, int srcH, long dstAddr, int dstW, int dstH, boolean hasTransparent) {
        if (!available) return -1;
        try {
            long res = (long) mhMipmapRgba8.invokeExact(srcAddr, srcW, srcH, dstAddr, dstW, dstH, (byte) (hasTransparent ? 1 : 0));
            return (int) res;
        } catch (Throwable t) {
            return -1;
        }
    }

    static int lz4Compress(long srcAddr, int srcLen, long dstAddr, int dstCap) {
        if (!available) return -1;
        try {
            return (int) (long) mhLz4Compress.invokeExact(srcAddr, (long) srcLen, dstAddr, (long) dstCap);
        } catch (Throwable t) {
            return -1;
        }
    }

    static int lz4Decompress(long srcAddr, int srcLen, long dstAddr, int dstCap) {
        if (!available) return -1;
        try {
            return (int) (long) mhLz4Decompress.invokeExact(srcAddr, (long) srcLen, dstAddr, (long) dstCap);
        } catch (Throwable t) {
            return -1;
        }
    }

    static int zlibCompress(long srcAddr, int srcLen, long dstAddr, int dstCap, int level) {
        if (!available) return -1;
        try {
            return (int) (long) mhZlibCompress.invokeExact(srcAddr, (long) srcLen, dstAddr, (long) dstCap, level);
        } catch (Throwable t) {
            return -1;
        }
    }

    static int zlibDecompress(long srcAddr, int srcLen, long dstAddr, int dstCap) {
        if (!available) return -1;
        try {
            return (int) (long) mhZlibDecompress.invokeExact(srcAddr, (long) srcLen, dstAddr, (long) dstCap);
        } catch (Throwable t) {
            return -1;
        }
    }

    static boolean free(long ptr) {
        if (!available || ptr == 0L) return false;
        try {
            mhFree.invokeExact(ptr);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
