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
        ByteBuffer buffer;
        try (ReadableByteChannel ch = Channels.newChannel(
                Objects.requireNonNull(STBHelper.class.getClassLoader().getResourceAsStream(resource), "Missing resource: " + resource))) {
            buffer = BufferUtils.createByteBuffer(size);
            while (ch.read(buffer) != -1) {
                if (buffer.remaining() == 0) {
                    ByteBuffer bigger = BufferUtils.createByteBuffer(buffer.capacity() * 3 / 2);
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
        int tex = GL32C.glGenTextures();
        GL32C.glActiveTexture(textureUnit);
        GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, tex);
        GL32C.glTexParameteri(GL32C.GL_TEXTURE_2D, GL32C.GL_TEXTURE_MAG_FILTER, GL32C.GL_LINEAR);
        GL32C.glTexParameteri(GL32C.GL_TEXTURE_2D, GL32C.GL_TEXTURE_MIN_FILTER, GL32C.GL_LINEAR);
        GL32C.glTexImage2D(GL32C.GL_TEXTURE_2D, 0, GL32C.GL_RGBA, width[0], height[0], 0, GL32C.GL_RGBA, GL32C.GL_UNSIGNED_BYTE, pixels);
        GL32C.glActiveTexture(GL32C.GL_TEXTURE0);
        MemoryUtil.memFree(pixels);
        return new int[] { width[0], height[0] };
    }

    public static ByteBuffer loadImageFromClasspath(String name, int size, int[] width, int[] height, int[] comp) {
        ByteBuffer data = readFromClasspath(name, size);
        return STBImage.stbi_load_from_memory(data, width, height, comp, 4);
    }
}
