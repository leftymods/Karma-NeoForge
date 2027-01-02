package net.neoforged.fml.earlydisplay;

/**
 * Thin ImmediateWindowProvider wrapper kept for META-INF/services compatibility.
 * Vulkan/Zink support has been removed; delegates directly to DisplayWindow after
 * logging the KarmaNeoForge startup banner once with CLI arguments.
 */
public final class KarmaZinkDisplayWindow extends DisplayWindow {
    public KarmaZinkDisplayWindow() {
        super();
    }

    @Override
    public Runnable initialize(String[] arguments) {
        try {
            KarmaProceduralFox.logStartupBannerOnce(arguments);
        } catch (Throwable t) {
            System.err.println("[KarmaDisplayWindow] Banner skipped: " + t);
        }
        return super.initialize(arguments);
    }
}
