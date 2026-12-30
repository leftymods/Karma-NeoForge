package net.neoforged.neoforge.internal;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.filter.AbstractFilter;

/**
 * Lightweight Log4j2 deduplication / rate-limit filter to stop modded log spam
 * (e.g. {@code productivebees}, {@code apotheosis}, {@code Moonlight}, {@code tacz_aero_compat},
 * {@code ConfigTracker}) from causing synchronous disk I/O microstutters on Render/Server threads.
 *
 * Allows the first 3 occurrences of each (logger, level, prefix) within a 60s window and
 * suppresses repeats. Never suppresses FATAL, Karma internal messages, OOM, or Crash logs.
 */
public final class KarmaLogRateLimitFilter extends AbstractFilter {
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final int ALLOW_FIRST = 3;
    private static final long WINDOW_MS = 60_000L;
    private static final int MAX_KEYS = 2_048;

    private static final class Bucket {
        volatile long windowStartMs;
        final AtomicInteger count = new AtomicInteger(0);

        Bucket(long now) {
            this.windowStartMs = now;
        }
    }

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>(256);

    private KarmaLogRateLimitFilter() {}

    public static void installOnce() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        try {
            if (LogManager.getContext(false) instanceof LoggerContext ctx) {
                ctx.getConfiguration().getRootLogger().addFilter(new KarmaLogRateLimitFilter());
                ctx.updateLoggers();
            }
        } catch (Throwable ignored) {
            // Never fail client startup if a launcher swaps the Log4j binding.
        }
    }

    @Override
    public Result filter(LogEvent event) {
        if (event == null) return Result.NEUTRAL;
        Level level = event.getLevel();
        if (level == null || level.isMoreSpecificThan(Level.FATAL)) return Result.NEUTRAL;
        if (!level.isLessSpecificThan(Level.WARN) && level != Level.INFO) return Result.NEUTRAL;

        String logger = event.getLoggerName();
        if (logger != null && logger.contains("Karma")) return Result.NEUTRAL;

        String msg = event.getMessage() != null ? event.getMessage().getFormattedMessage() : "";
        if (msg.isEmpty()) return Result.NEUTRAL;
        if (msg.contains("OutOfMemory") || msg.contains("Crash") || msg.contains("FATAL")) {
            return Result.NEUTRAL;
        }

        // Only rate-limit WARN/ERROR spam and known high-volume INFO raytrace spam.
        boolean isHighVolumeInfo = level == Level.INFO && msg.contains("tacz_aero_compat");
        if (level == Level.INFO && !isHighVolumeInfo) return Result.NEUTRAL;

        int cut = Math.min(msg.length(), 100);
        int nl = msg.indexOf('\n');
        if (nl > 0 && nl < cut) cut = nl;
        String key = (logger == null ? "" : logger) + '|' + level + '|' + msg.substring(0, cut);

        long now = System.currentTimeMillis();
        if (buckets.size() > MAX_KEYS) {
            buckets.clear();
        }
        Bucket b = buckets.computeIfAbsent(key, k -> new Bucket(now));
        if (now - b.windowStartMs > WINDOW_MS) {
            b.windowStartMs = now;
            b.count.set(1);
            return Result.NEUTRAL;
        }
        int seen = b.count.incrementAndGet();
        return seen <= ALLOW_FIRST ? Result.NEUTRAL : Result.DENY;
    }
}
