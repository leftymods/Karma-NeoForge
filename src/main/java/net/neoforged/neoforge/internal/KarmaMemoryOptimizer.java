package net.neoforged.neoforge.internal;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Built-in experimental memory optimizer modeled after FerriteCore 7.0.3 techniques
 * (currently: BakedQuad vertex-array deduplication with post-reload cache cleanup).
 * Disabled by default; controlled by ferriteModeEnabled in config/karma-experimental.properties.
 */
public final class KarmaMemoryOptimizer {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaMemoryOptimizer.class);
    private static final int MAX_CACHE_ENTRIES = 250_000;
    private static final ConcurrentHashMap<VertexKey, int[]> VERTEX_CACHE = new ConcurrentHashMap<>(16_384);
    private static final AtomicLong DEDUP_HITS = new AtomicLong();
    private static final AtomicLong SAVED_BYTES = new AtomicLong();

    private KarmaMemoryOptimizer() {}

    /**
     * Deduplicates identical BakedQuad vertex arrays (exact match via Arrays.equals).
     * Returns the canonical shared array when ferriteModeEnabled=true; otherwise returns input unchanged.
     */
    public static int[] dedupVertexData(int[] data) {
        if (data == null || data.length == 0 || !KarmaBetaConfig.isFerriteModeEnabled()) {
            return data;
        }
        VertexKey key = new VertexKey(data);
        int[] existing = VERTEX_CACHE.get(key);
        if (existing != null) {
            DEDUP_HITS.incrementAndGet();
            SAVED_BYTES.addAndGet((long) data.length * 4L + 16L);
            return existing;
        }
        if (VERTEX_CACHE.size() >= MAX_CACHE_ENTRIES) {
            return data;
        }
        int[] raced = VERTEX_CACHE.putIfAbsent(key, data);
        if (raced != null) {
            DEDUP_HITS.incrementAndGet();
            SAVED_BYTES.addAndGet((long) data.length * 4L + 16L);
            return raced;
        }
        return data;
    }

    /** Clears temporary deduplication maps after resource/model reload so they never pin RAM in-game. */
    public static void clearReloadCaches() {
        int entries = VERTEX_CACHE.size();
        if (entries > 0) {
            VERTEX_CACHE.clear();
            LOGGER.info("KarmaMemoryOptimizer: cleared {} cached vertex keys ({})", entries, statusSummary());
        }
    }

    public static long getDedupHits() {
        return DEDUP_HITS.get();
    }

    public static long getSavedBytes() {
        return SAVED_BYTES.get();
    }

    public static String statusSummary() {
        double mb = SAVED_BYTES.get() / (1024.0 * 1024.0);
        return String.format("dedup=%d, сэкономлено=%.2f МБ", DEDUP_HITS.get(), mb);
    }

    private static final class VertexKey {
        final int[] data;
        final int hash;

        VertexKey(int[] data) {
            this.data = data;
            this.hash = Arrays.hashCode(data);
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
