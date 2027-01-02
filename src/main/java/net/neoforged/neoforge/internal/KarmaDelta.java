package net.neoforged.neoforge.internal;

import com.github.luben.zstd.RecyclingBufferPool;
import com.github.luben.zstd.ZstdInputStream;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.DoubleConsumer;

/**
 * Binary delta applier supporting:
 * - KDL1 (0x4b444c31): uncompressed commands, 32-bit base offsets
 * - KDL2 (0x4b444c32): Zstd-compressed command stream, 64-bit base offsets
 *
 * Positive length: copy from base at offset. Negative length: literal bytes.
 */
public final class KarmaDelta {
    public static final int MAGIC_KDL1 = 0x4b444c31;
    public static final int MAGIC_KDL2 = 0x4b444c32;
    private static final long MAX_OUTPUT_BYTES = 128L * 1024 * 1024;

    private KarmaDelta() {}

    public static void apply(Path base, Path patch, Path output, long size, DoubleConsumer progress) throws IOException {
        if (size <= 0 || size > MAX_OUTPUT_BYTES) throw new IOException("Unexpected jar size: " + size);
        long written = 0;
        long total = size;
        long lastReportNs = 0L;
        try (var old = new RandomAccessFile(base.toFile(), "r");
                var rawIn = new DataInputStream(new BufferedInputStream(Files.newInputStream(patch)));
                var out = new BufferedOutputStream(Files.newOutputStream(output), 65536)) {
            int magic = rawIn.readInt();
            boolean isV2;
            if (magic == MAGIC_KDL1) {
                isV2 = false;
            } else if (magic == MAGIC_KDL2) {
                isV2 = true;
            } else {
                throw new IOException("Invalid delta magic: 0x" + Integer.toHexString(magic));
            }
            InputStream cmdStream = isV2
                    ? new BufferedInputStream(new ZstdInputStream(rawIn, RecyclingBufferPool.INSTANCE))
                    : rawIn;
            try (var input = new DataInputStream(cmdStream)) {
                byte[] block = new byte[65536];
                long baseLen = old.length();
                while (size > 0) {
                    int command = input.readInt();
                    long length = Math.abs((long) command);
                    if (length == 0 || length > block.length || length > size) {
                        throw new IOException("Invalid delta length: " + length);
                    }
                    if (command > 0) {
                        long offset = isV2 ? input.readLong() : Integer.toUnsignedLong(input.readInt());
                        if (offset < 0 || offset > baseLen - length) {
                            throw new IOException("Delta copy out of bounds: " + offset + "+" + length + " > " + baseLen);
                        }
                        old.seek(offset);
                        old.readFully(block, 0, (int) length);
                    } else {
                        input.readFully(block, 0, (int) length);
                    }
                    out.write(block, 0, (int) length);
                    written += length;
                    size -= length;
                    if (progress != null) {
                        long nowNs = System.nanoTime();
                        if (size == 0 || lastReportNs == 0L || nowNs - lastReportNs >= 80_000_000L) {
                            lastReportNs = nowNs;
                            progress.accept((double) written / total);
                        }
                    }
                }
                if (input.read() != -1) throw new IOException("Trailing delta data");
                if (isV2 && rawIn.read() != -1) throw new IOException("Trailing delta data after Zstd frame");
            }
        }
    }
}
