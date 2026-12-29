package net.neoforged.neoforge.internal;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hotwire-inspired runtime hot-reload, fault isolation, and static world-leak detector for Karma NeoForge.
 * Uses JVM Instrumentation when attached (-javaagent) and degrades gracefully to safe restart classification otherwise.
 */
public final class KarmaHotReload {
    private static final Logger LOGGER = LoggerFactory.getLogger(KarmaHotReload.class);
    private static volatile Instrumentation instrumentation;
    private static final Set<String> ISOLATED_MODS = ConcurrentHashMap.newKeySet();
    private static final Set<Class<?>> TRACKED_CLASSES = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Map<String, URLClassLoader> LIVE_LOADERS = new ConcurrentHashMap<>();
    private static final Map<String, List<Object>> LIVE_INSTANCES = new ConcurrentHashMap<>();
    // Sidecar holder map: attaches extra runtime state to existing instances without changing class layout (auto-GC'd).
    private static final WeakHashMap<Object, ConcurrentHashMap<String, Object>> SIDECAR_HOLDERS = new WeakHashMap<>();

    public enum ReloadKind {
        RESOURCES_ONLY("Можно применить без перезапуска (ресурсы/данные)"),
        RELOADABLE("Поддерживается горячее переопределение методов"),
        RESTART_REQUIRED("Требуется перезапуск (изменяет реестры/Mixin/классы)");

        public final String label;

        ReloadKind(String label) {
            this.label = label;
        }
    }

    public record LeakReport(String className, String fieldName, String targetType) {}

    private KarmaHotReload() {}

    /** Optional JVM agent hook: enables live ClassDefinition redefinition when Karma runs with -javaagent. */
    public static void premain(String args, Instrumentation inst) {
        instrumentation = inst;
        LOGGER.info("KarmaHotReload instrumentation attached (redefine={}, retransform={})",
                inst.isRedefineClassesSupported(), inst.isRetransformClassesSupported());
    }

    public static void agentmain(String args, Instrumentation inst) {
        premain(args, inst);
    }

    public static boolean isRedefineAvailable() {
        Instrumentation inst = instrumentation;
        return inst != null && inst.isRedefineClassesSupported();
    }

    /** Sidecar storage equivalent: stores dynamic per-instance mod fields safely with WeakHashMap GC cleanup. */
    public static void putSidecar(Object instance, String key, Object value) {
        if (instance == null || key == null) return;
        synchronized (SIDECAR_HOLDERS) {
            ConcurrentHashMap<String, Object> map = SIDECAR_HOLDERS.computeIfAbsent(instance, k -> new ConcurrentHashMap<>());
            if (value == null) map.remove(key);
            else map.put(key, value);
        }
    }

    public static Object getSidecar(Object instance, String key) {
        if (instance == null || key == null) return null;
        synchronized (SIDECAR_HOLDERS) {
            ConcurrentHashMap<String, Object> map = SIDECAR_HOLDERS.get(instance);
            return map == null ? null : map.get(key);
        }
    }

    /** Registers a mod class for static world-leak inspection on world unload. */
    public static void trackClass(Class<?> cls) {
        if (cls != null) TRACKED_CLASSES.add(cls);
    }

    /** Inspects a JAR to classify whether it can be hot-applied or safely requires a restart. */
    public static ReloadKind classifyJar(Path jarPath) {
        if (jarPath == null || !Files.isRegularFile(jarPath)) return ReloadKind.RESTART_REQUIRED;
        boolean hasClasses = false;
        boolean hasMixins = false;
        boolean hasAT = false;
        boolean hasAssetsOrData = false;
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.endsWith(".class")) hasClasses = true;
                else if (name.endsWith("mixins.json") || name.contains(".mixins.")) hasMixins = true;
                else if (name.endsWith("accesstransformer.cfg")) hasAT = true;
                else if (name.startsWith("assets/") || name.startsWith("data/")) hasAssetsOrData = true;
            }
        } catch (IOException e) {
            return ReloadKind.RESTART_REQUIRED;
        }
        if (!hasClasses && hasAssetsOrData) return ReloadKind.RESOURCES_ONLY;
        if (hasMixins || hasAT) return ReloadKind.RESTART_REQUIRED;
        // Brand-new JARs without Mixins or Access Transformers can be live-loaded via an isolated URLClassLoader
        // by default — Instrumentation (-javaagent) is only required to redefine already-loaded classes.
        return ReloadKind.RELOADABLE;
    }

    /** Attempts live bytecode redefinition of an already-loaded class (requires attached Instrumentation). */
    public static boolean redefineClass(Class<?> target, byte[] newBytecode) {
        Instrumentation inst = instrumentation;
        if (inst == null || !inst.isRedefineClassesSupported() || target == null || newBytecode == null) {
            return false;
        }
        try {
            inst.redefineClasses(new ClassDefinition(target, newBytecode));
            trackClass(target);
            LOGGER.info("Hot-redefined class {}", target.getName());
            return true;
        } catch (Throwable t) {
            LOGGER.warn("Live redefine failed for {} (restart required): {}", target.getName(), t.toString());
            return false;
        }
    }

    /** Fault isolation: disables a crashing mod JAR instead of letting it crash the entire game loop. */
    public static boolean runIsolated(String modFileName, Path modsDir, Runnable action) {
        if (ISOLATED_MODS.contains(modFileName)) return false;
        try {
            action.run();
            return true;
        } catch (Throwable t) {
            ISOLATED_MODS.add(modFileName);
            LOGGER.error("Isolated crashing mod {} to protect the game: {}", modFileName, t.toString());
            if (modsDir != null && KarmaModManifest.isSafeJarName(modFileName)) {
                Path active = modsDir.resolve(modFileName);
                Path disabled = modsDir.resolve(modFileName + ".disabled");
                try {
                    if (Files.isRegularFile(active)) {
                        Files.move(active, disabled, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException ignored) {}
            }
            return false;
        }
    }

    public static boolean isIsolated(String modFileName) {
        return ISOLATED_MODS.contains(modFileName);
    }

    /** Hotwire-style leaked-world detector: finds static fields still holding strong references to a Level. */
    public static List<LeakReport> checkWorldLeaks() {
        List<LeakReport> leaks = new ArrayList<>();
        for (Class<?> cls : TRACKED_CLASSES) {
            String cname = cls.getName();
            if (cname.startsWith("net.minecraft.") || cname.startsWith("java.")) continue;
            try {
                for (Field f : cls.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers())) continue;
                    if (!Level.class.isAssignableFrom(f.getType()) && f.getType() != Object.class) continue;
                    f.setAccessible(true);
                    Object val = f.get(null);
                    if (val instanceof Level lvl) {
                        leaks.add(new LeakReport(cname, f.getName(), lvl.getClass().getSimpleName()));
                    }
                }
            } catch (Throwable ignored) {
                // Skip inaccessible module fields safely
            }
        }
        return leaks;
    }

    /**
     * Dynamically loads a compatible mod JAR into an isolated child URLClassLoader at runtime
     * (without restarting the JVM) for mods that do not inject Mixins or Access Transformers.
     */
    public static boolean loadModJarLive(Path jarPath) {
        if (!KarmaBetaConfig.isBetaEnabled()) {
            LOGGER.info("Hot-swap beta features disabled (enable in karma-experimental.properties)");
            return false;
        }
        if (jarPath == null || !Files.isRegularFile(jarPath)) return false;
        String fileName = jarPath.getFileName().toString();
        ReloadKind kind = classifyJar(jarPath);
        if (kind == ReloadKind.RESTART_REQUIRED) {
            LOGGER.info("Mod {} requires restart ({})", fileName, kind.label);
            return false;
        }
        unloadModLive(fileName);
        return runIsolated(fileName, jarPath.getParent(), () -> {
            try {
                URLClassLoader loader = new URLClassLoader(
                        new URL[] { jarPath.toUri().toURL() },
                        KarmaHotReload.class.getClassLoader()
                );
                LIVE_LOADERS.put(fileName, loader);
                List<Class<?>> newlyLoaded = new ArrayList<>();
                try (JarFile jar = new JarFile(jarPath.toFile())) {
                    var entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        String name = entries.nextElement().getName();
                        if (!name.endsWith(".class") || name.equals("module-info.class")) continue;
                        String className = name.substring(0, name.length() - 6).replace('/', '.');
                        if (isRedefineAvailable()) {
                            try (var in = jar.getInputStream(jar.getJarEntry(name))) {
                                byte[] bytes = in.readAllBytes();
                                try {
                                    Class<?> existing = Class.forName(className, false, KarmaHotReload.class.getClassLoader());
                                    redefineClass(existing, bytes);
                                } catch (ClassNotFoundException ignored) {
                                    Class<?> c = loader.loadClass(className);
                                    trackClass(c);
                                    newlyLoaded.add(c);
                                }
                            }
                        } else {
                            // Load classes lazily so missing optional client/server classes don't abort a live load.
                            try {
                                Class<?> loaded = loader.loadClass(className);
                                trackClass(loaded);
                                newlyLoaded.add(loaded);
                            } catch (NoClassDefFoundError | UnsupportedClassVersionError ignored) {
                            }
                        }
                    }
                }
                int activated = activateEntrypoints(fileName, newlyLoaded);
                LOGGER.info("Hot-loaded {} into isolated runtime loader ({}, activated @Mod={})",
                        fileName, kind.label, activated);
            } catch (Exception e) {
                throw new RuntimeException("Failed live load of " + fileName, e);
            }
        });
    }

    /**
     * Instantiates any @Mod entrypoint classes in a live-loaded JAR so HUD, tooltip,
     * and NeoForge.EVENT_BUS listeners activate immediately without restarting the JVM.
     */
    private static int activateEntrypoints(String fileName, List<Class<?>> classes) {
        List<Object> created = new ArrayList<>();
        try {
            Class<?> modAnn = Class.forName("net.neoforged.fml.common.Mod");
            Class<?> busClass = Class.forName("net.neoforged.bus.api.IEventBus");
            Class<?> containerClass = Class.forName("net.neoforged.fml.ModContainer");
            Object eventBus = Class.forName("net.neoforged.bus.api.BusBuilder")
                    .getMethod("builder").invoke(null);
            Object modBus = eventBus.getClass().getMethod("build").invoke(eventBus);
            Object fallbackContainer = null;
            try {
                Object modList = Class.forName("net.neoforged.fml.ModList").getMethod("get").invoke(null);
                if (modList != null) {
                    var opt = (java.util.Optional<?>) modList.getClass()
                            .getMethod("getModContainerById", String.class).invoke(modList, "neoforge");
                    if (opt.isPresent()) fallbackContainer = opt.get();
                }
            } catch (Throwable ignored) {}

            for (Class<?> cls : classes) {
                try {
                    if (!cls.isAnnotationPresent(modAnn.asSubclass(java.lang.annotation.Annotation.class))) continue;
                    Object instance = null;
                    for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
                        Class<?>[] params = ctor.getParameterTypes();
                        ctor.setAccessible(true);
                        if (params.length == 2 && busClass.isAssignableFrom(params[0]) && containerClass.isAssignableFrom(params[1])) {
                            if (fallbackContainer != null) {
                                instance = ctor.newInstance(modBus, fallbackContainer);
                                break;
                            }
                        } else if (params.length == 1 && busClass.isAssignableFrom(params[0])) {
                            instance = ctor.newInstance(modBus);
                            break;
                        } else if (params.length == 0) {
                            instance = ctor.newInstance();
                            break;
                        }
                    }
                    if (instance != null) {
                        created.add(instance);
                        LOGGER.info("Activated live @Mod entrypoint: {}", cls.getName());
                    }
                } catch (Throwable t) {
                    LOGGER.warn("Could not activate @Mod {} in {}: {}", cls.getName(), fileName, t.toString());
                }
            }
        } catch (ClassNotFoundException ignored) {
            // Standalone non-FML environment (e.g. headless self-test)
        } catch (Throwable t) {
            LOGGER.warn("Entrypoint activation skipped for {}: {}", fileName, t.toString());
        }
        if (!created.isEmpty()) {
            LIVE_INSTANCES.put(fileName, created);
        }
        return created.size();
    }

    /** Closes and removes a dynamically hot-loaded mod's isolated URLClassLoader and unregisters live listeners. */
    public static boolean unloadModLive(String fileName) {
        if (fileName == null) return false;
        List<Object> instances = LIVE_INSTANCES.remove(fileName);
        if (instances != null && !instances.isEmpty()) {
            try {
                Object bus = Class.forName("net.neoforged.neoforge.common.NeoForge").getField("EVENT_BUS").get(null);
                var unregister = bus.getClass().getMethod("unregister", Object.class);
                for (Object inst : instances) {
                    try { unregister.invoke(bus, inst); } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
        }
        URLClassLoader old = LIVE_LOADERS.remove(fileName);
        if (old == null) return false;
        TRACKED_CLASSES.removeIf(cls -> cls.getClassLoader() == old);
        try {
            old.close();
            LOGGER.info("Unloaded live classloader for {}", fileName);
            return true;
        } catch (IOException e) {
            LOGGER.warn("Failed to close live classloader for {}: {}", fileName, e.getMessage());
            return false;
        }
    }

    public static int liveLoadedCount() {
        return LIVE_LOADERS.size();
    }

    /** Returns a compact Russian status summary of the hot-reload engine state. */
    public static String statusSummary() {
        return "HotReload: agent=" + (isRedefineAvailable() ? "активен" : "нет (-javaagent)")
                + ", live-загружено=" + LIVE_LOADERS.size()
                + ", изолировано=" + ISOLATED_MODS.size()
                + ", отслеживается классов=" + TRACKED_CLASSES.size();
    }
}
