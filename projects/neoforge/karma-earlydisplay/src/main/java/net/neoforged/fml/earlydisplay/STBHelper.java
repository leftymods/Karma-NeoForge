package net.neoforged.fml.earlydisplay;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryUtil;

public class STBHelper {
    private static final String[] FOX_SHEETS = {
        "fox_berries.png",
        "fox_flip.png",
        "fox_sleep.png",
        "fox_chase.png",
        "fox_running.png"
    };

    // Procedural coat palettes applied to the loading fox RGBA sheet on every launch (no repeats back-to-back).
    // Format: { furR, furG, furB, darkR, darkG, darkB, tipR, tipG, tipB } — null keeps original sheet colors.
    private static final String[] COAT_NAMES = {
        "red", "snow", "silver", "cross", "fennec", "sakura", "spirit"
    };
    private static final int[][] COAT_PALETTES = {
        null,                                               // red (original)
        { 222, 232, 240,  42,  54,  64, 250, 253, 255 },    // snow
        {  54,  56,  66,  22,  24,  28, 218, 222, 235 },    // silver
        { 168,  88,  36,  36,  26,  22, 242, 236, 225 },    // cross
        { 228, 194, 138, 145, 112,  74, 252, 246, 232 },    // fennec
        { 240, 162, 184, 142,  74,  96, 255, 245, 248 },    // sakura
        { 110, 206, 232,  34,  82, 112, 236, 252, 255 }     // spirit
    };

    private static int pickCoatIndex() {
        String forced = System.getProperty("karma.fox.coat", "random").trim().toLowerCase();
        if (!"random".equals(forced)) {
            for (int i = 0; i < COAT_NAMES.length; i++) {
                if (COAT_NAMES[i].equals(forced)) {
                    return i;
                }
            }
        }
        Path stateFile = Paths.get(System.getProperty("java.io.tmpdir"), "karma-loading-fox-coat.last");
        String prev = "";
        try {
            if (Files.isRegularFile(stateFile)) {
                prev = new String(Files.readAllBytes(stateFile), StandardCharsets.UTF_8).trim();
            }
        } catch (IOException ignored) {
        }
        List<Integer> choices = new ArrayList<>();
        for (int i = 0; i < COAT_NAMES.length; i++) {
            if (!COAT_NAMES[i].equals(prev)) {
                choices.add(i);
            }
        }
        int picked = choices.isEmpty() ? 0 : choices.get(new Random().nextInt(choices.size()));
        try {
            Files.write(stateFile, COAT_NAMES[picked].getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
        return picked;
    }

    private static void applyCoatToRgba(ByteBuffer pixels, int width, int height, int[] pal) {
        if (pal == null || pixels == null) {
            return;
        }
        int total = width * height * 4;
        for (int i = 0; i + 3 < total; i += 4) {
            int a = pixels.get(i + 3) & 0xFF;
            if (a < 10) continue;
            int r = pixels.get(i) & 0xFF;
            int g = pixels.get(i + 1) & 0xFF;
            int b = pixels.get(i + 2) & 0xFF;
            double lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
            int maxC = Math.max(r, Math.max(g, b));
            int minC = Math.min(r, Math.min(g, b));
            double sat = maxC > 0 ? (maxC - minC) / (double) maxC : 0.0;
            int nr, ng, nb;
            if (lum > 0.86 && sat < 0.16) {
                nr = (int) Math.round(pal[6] * lum);
                ng = (int) Math.round(pal[7] * lum);
                nb = (int) Math.round(pal[8] * lum);
            } else if (lum < 0.16) {
                continue;
            } else if (lum < 0.28) {
                double dt = lum / 0.28;
                nr = (int) Math.round(pal[3] * (0.65 + 0.55 * dt));
                ng = (int) Math.round(pal[4] * (0.65 + 0.55 * dt));
                nb = (int) Math.round(pal[5] * (0.65 + 0.55 * dt));
            } else {
                double ft = Math.max(0.45, Math.min(1.28, (lum + 0.15) * 1.12));
                nr = Math.min(255, (int) Math.round(pal[0] * ft));
                ng = Math.min(255, (int) Math.round(pal[1] * ft));
                nb = Math.min(255, (int) Math.round(pal[2] * ft));
            }
            pixels.put(i, (byte) Math.max(0, Math.min(255, nr)));
            pixels.put(i + 1, (byte) Math.max(0, Math.min(255, ng)));
            pixels.put(i + 2, (byte) Math.max(0, Math.min(255, nb)));
        }
    }

    private static String resolveResource(String name) {
        if (!"fox_running.png".equals(name)) {
            return name;
        }
        ClassLoader cl = STBHelper.class.getClassLoader();
        List<String> available = new ArrayList<>();
        for (String candidate : FOX_SHEETS) {
            if (cl.getResource(candidate) != null) {
                available.add(candidate);
            }
        }
        if (available.size() <= 1) {
            return name;
        }
        Path stateFile = Paths.get(System.getProperty("java.io.tmpdir"), "karma-loading-fox.last");
        String prev = "";
        try {
            if (Files.isRegularFile(stateFile)) {
                prev = new String(Files.readAllBytes(stateFile), StandardCharsets.UTF_8).trim();
            }
        } catch (IOException ignored) {
        }
        List<String> choices = new ArrayList<>();
        for (String candidate : available) {
            if (!candidate.equals(prev)) {
                choices.add(candidate);
            }
        }
        if (choices.isEmpty()) {
            choices = available;
        }
        String picked = choices.get(new Random().nextInt(choices.size()));
        try {
            Files.write(stateFile, picked.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
        return picked;
    }

    public static ByteBuffer readFromClasspath(String name, int size) {
        String resource = resolveResource(name);
        int initialSize = size > 0 ? size : 4096;
        ByteBuffer buffer;
        try (ReadableByteChannel ch = Channels.newChannel(
                Objects.requireNonNull(STBHelper.class.getClassLoader().getResourceAsStream(resource), "Missing resource: " + resource))) {
            buffer = BufferUtils.createByteBuffer(initialSize);
            while (ch.read(buffer) != -1) {
                if (buffer.remaining() == 0) {
                    int nextCapacity = Math.max(buffer.capacity() + 1024, buffer.capacity() * 3 / 2);
                    ByteBuffer bigger = BufferUtils.createByteBuffer(nextCapacity);
                    buffer.flip();
                    bigger.put(buffer);
                    buffer = bigger;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        buffer.flip();
        return MemoryUtil.memSlice(buffer);
    }

    public static int[] loadTextureFromClasspath(String name, int size, int textureUnit) {
        int[] width = new int[1];
        int[] height = new int[1];
        int[] comp = new int[1];
        ByteBuffer pixels = loadImageFromClasspath(name, size, width, height, comp);
        if (pixels == null) {
            System.err.println("[STBHelper] Failed to decode image '" + name + "': " + STBImage.stbi_failure_reason());
            return new int[] { 0, 0 };
        }
        int prevActive = GL32C.glGetInteger(GL32C.GL_ACTIVE_TEXTURE);
        try {
            if ("fox_running.png".equals(name)) {
                int coatIdx = pickCoatIndex();
                applyCoatToRgba(pixels, width[0], height[0], COAT_PALETTES[coatIdx]);
            }
            int tex = GL32C.glGenTextures();
            GL32C.glActiveTexture(textureUnit);
            GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, tex);
            int filter = Boolean.parseBoolean(System.getProperty("karma.fox.pixelated", "false"))
                ? GL32C.GL_NEAREST : GL32C.GL_LINEAR;
            GL32C.glTexParameteri(GL32C.GL_TEXTURE_2D, GL32C.GL_TEXTURE_MAG_FILTER, filter);
            GL32C.glTexParameteri(GL32C.GL_TEXTURE_2D, GL32C.GL_TEXTURE_MIN_FILTER, filter);
            GL32C.glTexImage2D(GL32C.GL_TEXTURE_2D, 0, GL32C.GL_RGBA, width[0], height[0], 0, GL32C.GL_RGBA, GL32C.GL_UNSIGNED_BYTE, pixels);
            return new int[] { width[0], height[0] };
        } finally {
            GL32C.glActiveTexture(prevActive);
            STBImage.stbi_image_free(pixels);
        }
    }

    public static ByteBuffer loadImageFromClasspath(String name, int size, int[] width, int[] height, int[] comp) {
        ByteBuffer data = readFromClasspath(name, size);
        return STBImage.stbi_load_from_memory(data, width, height, comp, 4);
    }
}
