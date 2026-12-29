package karma.installer;

import com.google.gson.*;
import java.awt.GraphicsEnvironment;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.jar.JarFile;
import javax.swing.*;
import net.minecraftforge.installer.SimpleInstaller;

public final class KarmaInstaller {
    private static final String NEO = "net.neoforged";
    private static final String PACK = "mmc-pack.json";
    private static final String PATCH = "patches/net.neoforged.json";
    private static final List<String> CONFLICTS = Arrays.asList("net.minecraftforge", "net.fabricmc.fabric-loader", "org.quiltmc.quilt-loader", "com.mumfrey.liteloader");

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "--install-prism".equals(args[0])) {
            installPrism(Paths.get(args[1]).toRealPath());
            return;
        }
        if (args.length == 0 && !GraphicsEnvironment.isHeadless()) {
            try {
                int choice = JOptionPane.showOptionDialog(null, "Выберите способ установки", "Karma NeoForge",
                        JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null,
                        new String[] {"Prism / HalkyLauncher", "Minecraft Launcher", "Сервер / другие действия"}, null);
                if (choice < 0) return;
                if (choice != 2) {
                    Path base = Paths.get(System.getenv().getOrDefault("APPDATA", System.getProperty("user.home")));
                    Path dir = SimpleInstaller.getMCDir().toPath();
                    if (choice == 0) {
                        dir = base;
                        for (String name : Arrays.asList("HalkyLauncher", "PrismLauncher", "MultiMC", ".local/share/PrismLauncher")) {
                            Path candidate = base.resolve(name).resolve("instances");
                            if (Files.isDirectory(candidate)) { dir = candidate; break; }
                        }
                    }
                    JFileChooser picker = new JFileChooser(dir.toFile());
                    if (choice == 1) picker.setSelectedFile(dir.toFile());
                    picker.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
                    picker.setDialogTitle(choice == 0 ? "Выберите папку экземпляра с mmc-pack.json" : "Выберите каталог Minecraft");
                    if (picker.showDialog(null, "Установить") != JFileChooser.APPROVE_OPTION) return;
                    Path selected = picker.getSelectedFile().toPath().toAbsolutePath();
                    if (choice == 0) {
                        installPrism(selected.toRealPath());
                        JOptionPane.showMessageDialog(null, "Karma установлена: " + selected + "\nОткройте экземпляр в лаунчере.");
                        return;
                    }
                    // The legacy CLI exits the JVM, so run it separately and report its result.
                    Path log = Files.createTempFile("karma-install-", ".log");
                    String exe = File.separatorChar == '\\' ? "javaw.exe" : "java";
                    Process child = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", exe).toString(),
                            "-jar", installerPath().toString(), "--install-client", selected.toString())
                            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                    JDialog progress = new JDialog();
                    progress.setTitle("Karma NeoForge");
                    progress.add(new JLabel("  Установка Minecraft: " + selected + "  "));
                    progress.pack();
                    progress.setLocationRelativeTo(null);
                    progress.setVisible(true);
                    int status;
                    try { status = child.waitFor(); } finally { progress.dispose(); }
                    if (status != 0) throw new IOException("Ошибка установки. Журнал: " + log);
                    JOptionPane.showMessageDialog(null, "Karma установлена: " + selected);
                    return;
                }
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(null, ex.toString(), "Ошибка установки", JOptionPane.ERROR_MESSAGE);
                return;
            }
        }
        for (int i = 0; i < args.length; i++) {
            if ("--install-client".equals(args[i]) || args[i].startsWith("--install-client=")) {
                String path = args[i].contains("=") ? args[i].substring(args[i].indexOf('=') + 1)
                        : i + 1 < args.length && !args[i + 1].startsWith("-") ? args[i + 1] : SimpleInstaller.getMCDir().getAbsolutePath();
                prepareClient(Paths.get(path));
                break;
            }
        }
        SimpleInstaller.main(args);
    }

    private static Path installerPath() throws Exception {
        return Paths.get(KarmaInstaller.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    static void prepareClient(Path dir) throws IOException {
        if (Files.exists(dir.resolve(PACK))) throw new IOException("Для этого экземпляра выберите Prism / HalkyLauncher");
        Files.createDirectories(dir);
        Path profiles = dir.resolve("launcher_profiles.json");
        if (Files.notExists(profiles) && Files.notExists(dir.resolve("launcher_profiles_microsoft_store.json"))) {
            Files.write(profiles, "{\"profiles\":{}}".getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
        }
    }

    private static JsonObject read(InputStream input) throws IOException {
        try (Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }

    private static JsonElement field(JsonObject obj, String key) {
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            if (key.equals(entry.getKey())) return entry.getValue();
        }
        throw new IllegalArgumentException("Нет поля: " + key);
    }

    private static String value(JsonObject obj, String key) { return field(obj, key).getAsString(); }

    private static JsonObject uid(String id) {
        JsonObject item = new JsonObject();
        item.addProperty("uid", id);
        return item;
    }

    private static JsonArray libraries(JsonObject source) {
        JsonArray result = new JsonArray();
        for (JsonElement entry : field(source, "libraries").getAsJsonArray()) {
            String name = value(entry.getAsJsonObject(), "name");
            // Prism inherits Log4j from Minecraft. Local loader artifacts are added below.
            if (!name.startsWith("org.apache.logging.log4j:") && !name.startsWith("net.neoforged:neoforge:")) result.add(entry);
        }
        return result;
    }

    private static JsonObject artifact(String name, String url, String sha, long size) {
        JsonObject lib = new JsonObject(), downloads = new JsonObject(), file = new JsonObject();
        lib.addProperty("name", name);
        file.addProperty("url", url);
        file.addProperty("sha1", sha);
        file.add("size", new JsonPrimitive(size));
        downloads.add("artifact", file);
        lib.add("downloads", downloads);
        return lib;
    }

    private static JsonObject local(Path file, String version, String kind) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) != -1;) digest.update(buf, 0, n);
        }
        StringBuilder sha = new StringBuilder();
        for (byte b : digest.digest()) sha.append(String.format("%02x", b & 255));
        JsonObject lib = artifact("net.neoforged:neoforge:" + version + ":" + kind, file.toUri().toASCIIString(), sha.toString(), Files.size(file));
        lib.getAsJsonObject("downloads").getAsJsonObject("artifact").addProperty("path", "net/neoforged/neoforge/" + version + "/" + file.getFileName());
        return lib;
    }

    private static void save(Path target, JsonObject object) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), "karma-", ".tmp");
        try {
            Files.write(tmp, object.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    private static void installPrism(Path instance) throws Exception {
        Path packFile = instance.resolve(PACK), patchFile = instance.resolve(PATCH);
        if (!Files.isRegularFile(instance.resolve("instance.cfg")) || !Files.isRegularFile(packFile))
            throw new IOException("Выберите экземпляр Prism с instance.cfg и mmc-pack.json, а не папку minecraft");
        JsonObject pack = read(Files.newInputStream(packFile));
        if (field(pack, "formatVersion").getAsInt() != 1) throw new IOException("Неизвестный формат Prism");
        JsonObject profile = read(KarmaInstaller.class.getResourceAsStream("/install_profile.json"));
        JsonObject launch = read(KarmaInstaller.class.getResourceAsStream("/version.json"));
        String mc = value(profile, "minecraft"), version = value(profile, "version").replaceFirst("^neoforge-", "");
        if (!version.matches("[0-9]+(\\.[0-9]+)+[-a-zA-Z0-9.]*")) throw new IOException("Неизвестная версия: " + version);
        JsonArray components = field(pack, "components").getAsJsonArray();
        JsonObject neo = null;
        boolean matches = false;
        for (JsonElement e : components) {
            JsonObject component = e.getAsJsonObject();
            String id = value(component, "uid");
            if (CONFLICTS.contains(id)) throw new IOException("Несовместимый загрузчик: " + id);
            if ("net.minecraft".equals(id)) matches = mc.equals(value(component, "version"));
            if (NEO.equals(id)) {
                if (neo != null) throw new IOException("Повтор компонента NeoForge");
                neo = component;
            }
        }
        if (!matches) throw new IOException("Нужен экземпляр Minecraft " + mc);
        if (neo == null) { neo = uid(NEO); components.add(neo); }
        JsonArray requires = new JsonArray(), conflicts = new JsonArray();
        JsonObject game = uid("net.minecraft");
        game.addProperty("equals", mc);
        requires.add(game);
        for (String id : CONFLICTS) conflicts.add(uid(id));
        neo.addProperty("version", version);
        neo.addProperty("cachedVersion", version);
        neo.addProperty("cachedName", "NeoForge");
        neo.add("cachedRequires", requires);
        neo.add("cachedConflicts", conflicts);
        JsonObject patch = uid(NEO);
        patch.add("formatVersion", new JsonPrimitive(1));
        patch.add("order", new JsonPrimitive(5));
        patch.addProperty("version", version);
        patch.addProperty("name", "NeoForge");
        patch.addProperty("type", "release");
        patch.add("releaseTime", field(launch, "releaseTime"));
        patch.add("requires", requires);
        patch.add("conflicts", conflicts);
        patch.addProperty("mainClass", "io.github.zekerzhayard.forgewrapper.installer.Main");
        StringBuilder args = new StringBuilder("--username ${auth_player_name} --version ${version_name} --gameDir ${game_directory} --assetsDir ${assets_root} --assetIndex ${assets_index_name} --uuid ${auth_uuid} --accessToken ${auth_access_token} --userType ${user_type} --versionType ${version_type}");
        for (JsonElement arg : field(launch.getAsJsonObject("arguments"), "game").getAsJsonArray()) args.append(' ').append(arg.getAsString());
        patch.addProperty("minecraftArguments", args.toString());
        JsonArray libs = new JsonArray();
        libs.add(artifact("io.github.zekerzhayard:ForgeWrapper:prism-2026-08-01", "https://files.prismlauncher.org/maven/io/github/zekerzhayard/ForgeWrapper/prism-2026-08-01/ForgeWrapper-prism-2026-08-01.jar", "852b7e59748da1512d40e38407eadb1f0031a996", 29800));
        for (JsonElement lib : libraries(launch)) libs.add(lib);
        patch.add("libraries", libs);
        JsonArray files = libraries(profile);
        Path self = installerPath();
        Path store = instance.resolve("custom-libraries/net/neoforged/neoforge").resolve(version);
        String prefix = "neoforge-" + version + "-";
        try (JarFile jar = new JarFile(self.toFile())) {
            String entry = "maven/net/neoforged/neoforge/" + version + "/" + prefix + "universal.jar";
            if (jar.getJarEntry(entry) == null) throw new IOException("Установщик не содержит universal.jar");
            Files.createDirectories(store);
            Path installer = store.resolve(prefix + "installer.jar"), universal = store.resolve(prefix + "universal.jar");
            if (!self.equals(installer)) copy(Files.newInputStream(self), installer);
            copy(jar.getInputStream(jar.getJarEntry(entry)), universal);
            files.add(local(installer, version, "installer"));
            files.add(local(universal, version, "universal"));
            String edRel = "net/neoforged/fancymodloader/earlydisplay/4.0.45-karma/earlydisplay-4.0.45-karma.jar";
            if (jar.getJarEntry("maven/" + edRel) != null) {
                Path edTarget = instance.resolve("custom-libraries").resolve(edRel);
                Files.createDirectories(edTarget.getParent());
                copy(jar.getInputStream(jar.getJarEntry("maven/" + edRel)), edTarget);
                JsonObject edLib = local(edTarget, "4.0.45-karma", "earlydisplay");
                edLib.addProperty("name", "net.neoforged.fancymodloader:earlydisplay:4.0.45-karma");
                edLib.getAsJsonObject("downloads").getAsJsonObject("artifact").addProperty("path", edRel);
                // Replace the placeholder earlydisplay entry in mavenFiles with the local file:// URI
                JsonArray replaced = new JsonArray();
                for (JsonElement fe : files) {
                    if (!"net.neoforged.fancymodloader:earlydisplay:4.0.45-karma".equals(value(fe.getAsJsonObject(), "name"))) {
                        replaced.add(fe);
                    }
                }
                replaced.add(edLib);
                files = replaced;
            }
        }
        patch.add("mavenFiles", files);
        Files.createDirectories(patchFile.getParent());
        Path backup = Files.createTempDirectory(instance, "karma-backup-");
        Files.copy(packFile, backup.resolve(PACK));
        boolean existed = Files.exists(patchFile);
        if (existed) Files.copy(patchFile, backup.resolve("net.neoforged.json"));
        save(patchFile, patch);
        try { save(packFile, pack); }
        catch (IOException ex) {
            if (existed) Files.copy(backup.resolve("net.neoforged.json"), patchFile, StandardCopyOption.REPLACE_EXISTING);
            else Files.deleteIfExists(patchFile);
            throw ex;
        }
        System.out.println("Installed Karma " + version + "; backup: " + backup);
    }

    private static void copy(InputStream source, Path target) throws IOException {
        try (InputStream in = source) {
            Path tmp = Files.createTempFile(target.getParent(), "karma-", ".tmp");
            try {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(tmp); }
        }
    }
}
