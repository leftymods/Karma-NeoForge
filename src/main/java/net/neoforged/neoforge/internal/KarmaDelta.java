package net.neoforged.neoforge.internal;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.DoubleConsumer;

/** Positive length: copy from base at offset. Negative length: literal bytes. */
public final class KarmaDelta {
    private KarmaDelta() {}

    public static void apply(Path base, Path patch, Path output, long size, DoubleConsumer progress) throws IOException {
        if (size <= 0 || size > 128L * 1024 * 1024) throw new IOException("Unexpected jar size");
        long written = 0;
        try (var old = new RandomAccessFile(base.toFile(), "r");
                var input = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(patch)));
                var out = Files.newOutputStream(output)) {
            if (input.readInt() != 0x4b444c31) throw new IOException("Invalid delta");
            byte[] block = new byte[65536];
            while (size > 0) {
                int command = input.readInt();
                long length = Math.abs((long) command);
                if (length == 0 || length > block.length || length > size) throw new IOException("Invalid delta length");
                if (command > 0) {
                    old.seek(input.readInt());
                    old.readFully(block, 0, command);
                } else input.readFully(block, 0, (int) length);
                out.write(block, 0, (int) length);
                written += length;
                size -= length;
                if (progress != null) progress.accept((double) written / (written + size));
            }
            if (input.read() != -1) throw new IOException("Trailing delta data");
        }
    }
}
