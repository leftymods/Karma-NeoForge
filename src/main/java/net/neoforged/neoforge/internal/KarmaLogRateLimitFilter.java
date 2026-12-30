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
    private final AtomicBoolean cleaning = new AtomicBoolean(false);

    private KarmaLogRateLimitFilter() {}

    public static void installOnce() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        try {
            if (LogManager.getContext(false) instanceof LoggerContext ctx) {
                // Attach at Configuration level (NOT only RootLogger) so child/mod loggers
                // (Moonlight, BlockStateModelLoader, apotheosis, LootDataType, copycats) are filtered too.
                ctx.getConfiguration().addFilter(new KarmaLogRateLimitFilter());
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
        if (level == null || (level != Level.WARN && level != Level.ERROR && level != Level.INFO)) {
            return Result.NEUTRAL;
        }

        String logger = event.getLoggerName();
        if (logger != null && logger.contains("Karma")) return Result.NEUTRAL;

        // Avoid formatting every INFO log across 130+ mods: only tacz_aero_compat INFO spam is rate-limited.
        if (level == Level.INFO && (logger == null || !logger.contains("tacz_aero_compat"))) {
            return Result.NEUTRAL;
        }

        String msg = event.getMessage() != null ? event.getMessage().getFormattedMessage() : "";
        if (msg.isEmpty()) return Result.NEUTRAL;
        if (msg.contains("OutOfMemory") || msg.contains("Crash") || msg.contains("FATAL")) {
            return Result.NEUTRAL;
        }

        int cut = Math.min(msg.length(), 140);
        int nl = msg.indexOf('\n');
        if (nl > 0 && nl < cut) cut = nl;
        String normalized = normalizeForKey(msg.substring(0, cut));
        String key = (logger == null ? "" : logger) + '|' + level + '|' + normalized;

        long now = System.currentTimeMillis();
        if (buckets.size() > MAX_KEYS) {
            if (cleaning.compareAndSet(false, true)) {
                try {
                    buckets.entrySet().removeIf(e -> now - e.getValue().windowStartMs > WINDOW_MS);
                } finally {
                    cleaning.set(false);
                }
            }
            if (buckets.size() > MAX_KEYS) {
                return Result.NEUTRAL;
            }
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

    /** Strips resource IDs (mod:path) and numbers so repetitive per-block/per-item errors collapse cleanly. */
    private static String normalizeForKey(String s) {
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isDigit(c)) {
                out.append('#');
                while (i < n && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) i++;
                continue;
            }
            if (c == ':' && out.length() > 0 && isIdChar(s.charAt(i - 1)) && i + 1 < n && isIdChar(s.charAt(i + 1))) {
                // Trim preceding namespace token and skip following path token.
                while (out.length() > 0 && isIdChar(out.charAt(out.length() - 1))) {
                    out.setLength(out.length() - 1);
                }
                i++;
                while (i < n && (isIdChar(s.charAt(i)) || s.charAt(i) == '/')) i++;
                out.append("<id>");
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static boolean isIdChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
    }
}
