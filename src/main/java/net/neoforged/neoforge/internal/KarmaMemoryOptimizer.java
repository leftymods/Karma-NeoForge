package net.neoforged.neoforge.internal;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Built-in experimental memory optimizer modeled after FerriteCore 7.0.3 techniques
 * (currently: BakedQuad vertex-array deduplication with post-reload cache cleanup).
 * Enabled by default; controlled by ferriteModeEnabled in config/karma-experimental.properties.
 */
public final class KarmaMemoryOptimizer {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaMemoryOptimizer.class);
    private static final int MAX_CACHE_ENTRIES = 600_000;
    private static final int MAX_SHAPE_CACHE_ENTRIES = 64_000;
    private static volatile CacheBucket<VertexKey, int[]> VERTEX_BUCKET = new CacheBucket<>(16_384);
    private static volatile CacheBucket<List<AABB>, VoxelShape> SHAPE_BUCKET = new CacheBucket<>(4_096);
    private static final AtomicLong DEDUP_HITS = new AtomicLong();
    private static final AtomicLong SHAPE_HITS = new AtomicLong();
    private static final AtomicLong SAVED_BYTES = new AtomicLong();
    private static final ThreadLocal<VertexKey> LOOKUP_KEY = ThreadLocal.withInitial(() -> new VertexKey(null, 0));

    private static final class CacheBucket<K, V> {
        final ConcurrentHashMap<K, V> map;
        final AtomicInteger size = new AtomicInteger();

        CacheBucket(int initialCapacity) {
            this.map = new ConcurrentHashMap<>(initialCapacity);
        }
    }

    private KarmaMemoryOptimizer() {}

    /**
     * Deduplicates identical BakedQuad vertex arrays (exact match via Arrays.equals).
     * Returns the canonical shared array when ferriteModeEnabled=true; otherwise returns input unchanged.
     */
    public static int[] dedupVertexData(int[] data) {
        if (data == null || data.length == 0 || !KarmaBetaConfig.isFerriteModeEnabled()) {
            return data;
        }
        CacheBucket<VertexKey, int[]> bucket = VERTEX_BUCKET;
        if (bucket.size.get() >= MAX_CACHE_ENTRIES) {
            return data;
        }
        VertexKey lookupKey = LOOKUP_KEY.get();
        int hash = Arrays.hashCode(data);
        lookupKey.reset(data, hash);
        int[] existing;
        try {
            existing = bucket.map.get(lookupKey);
        } finally {
            lookupKey.clear();
        }
        if (existing != null) {
            DEDUP_HITS.incrementAndGet();
            SAVED_BYTES.addAndGet((long) data.length * 4L + 16L);
            return existing;
        }
        if (bucket.size.incrementAndGet() > MAX_CACHE_ENTRIES) {
            bucket.size.decrementAndGet();
            return data;
        }
        // Only clone on insert so cache hits avoid allocating a copy of every quad vertex array.
        VertexKey storedKey = new VertexKey(data.clone(), hash);
        int[] raced = bucket.map.putIfAbsent(storedKey, storedKey.data);
        if (raced != null) {
            bucket.size.decrementAndGet();
            DEDUP_HITS.incrementAndGet();
            SAVED_BYTES.addAndGet((long) data.length * 4L + 16L);
            return raced;
        }
        return storedKey.data;
    }

    /**
     * Deduplicates identical VoxelShape instances on BOTH client and dedicated server
     * using exact AABB-list equality when ferriteModeEnabled=true.
     */
    public static VoxelShape dedupShape(VoxelShape shape) {
        if (shape == null || shape.isEmpty() || shape == Shapes.block() || !KarmaBetaConfig.isFerriteModeEnabled()) {
            return shape;
        }
        CacheBucket<List<AABB>, VoxelShape> bucket = SHAPE_BUCKET;
        if (bucket.size.get() >= MAX_SHAPE_CACHE_ENTRIES) {
            return shape;
        }
        List<AABB> boxes = shape.toAabbs();
        if (boxes.isEmpty() || boxes.size() > 64) {
            return shape;
        }
        VoxelShape existing = bucket.map.get(boxes);
        if (existing != null) {
            SHAPE_HITS.incrementAndGet();
            return existing;
        }
        if (bucket.size.incrementAndGet() > MAX_SHAPE_CACHE_ENTRIES) {
            bucket.size.decrementAndGet();
            return shape;
        }
        VoxelShape raced = bucket.map.putIfAbsent(boxes, shape);
        if (raced != null) {
            bucket.size.decrementAndGet();
            SHAPE_HITS.incrementAndGet();
            return raced;
        }
        return shape;
    }

    /** Clears temporary deduplication maps after resource/model reload so they never pin RAM in-game. */
    public static void clearReloadCaches() {
        CacheBucket<VertexKey, int[]> old = VERTEX_BUCKET;
        int entries = old.map.size();
        if (entries > 0) {
            VERTEX_BUCKET = new CacheBucket<>(16_384);
            LOGGER.info("KarmaMemoryOptimizer: dropped {} cached vertex keys ({})", entries, statusSummary());
        }
    }

    /** Clears the VoxelShape deduplication cache explicitly (not called during model reload). */
    public static void clearShapeCache() {
        CacheBucket<List<AABB>, VoxelShape> old = SHAPE_BUCKET;
        int entries = old.map.size();
        if (entries > 0) {
            SHAPE_BUCKET = new CacheBucket<>(4_096);
            LOGGER.info("KarmaMemoryOptimizer: dropped {} cached voxel shapes", entries);
        }
    }

    public static long getDedupHits() {
        return DEDUP_HITS.get();
    }

    public static long getShapeDedupHits() {
        return SHAPE_HITS.get();
    }

    public static long getSavedBytes() {
        return SAVED_BYTES.get();
    }

    public static String statusSummary() {
        double mb = SAVED_BYTES.get() / (1024.0 * 1024.0);
        return String.format("quad=%d (%.2f МБ), shape=%d", DEDUP_HITS.get(), mb, SHAPE_HITS.get());
    }

    private static final class VertexKey {
        int[] data;
        int hash;

        VertexKey(int[] data, int hash) {
            this.data = data;
            this.hash = hash;
        }

        void reset(int[] data, int hash) {
            this.data = data;
            this.hash = hash;
        }

        void clear() {
            this.data = null;
            this.hash = 0;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof VertexKey other)) return false;
            return hash == other.hash && Arrays.equals(data, other.data);
        }
    }
}
