package net.crafter.plugin.nukkit;

import cn.nukkit.plugin.PluginBase;
import net.crafter.plugin.core.platform.CrafterLog;

import java.lang.reflect.Method;
import java.util.function.BooleanSupplier;

/**
 * Logs through the plugin logger. Cloudburst Nukkit's logger has {@code info/warning/error}; PowerNukkitX 2.x uses an
 * SLF4J logger with {@code info/warn/error}. The methods are resolved once by name so one jar works on both.
 */
final class NukkitLog implements CrafterLog {

    private final Object logger;
    private final Method info;
    private final Method warn;
    private final Method error;
    private final BooleanSupplier debug;

    NukkitLog(PluginBase plugin, BooleanSupplier debug) {
        this.logger = plugin.getLogger();
        this.debug = debug;
        this.info = find(logger, "info");
        this.warn = find(logger, "warning", "warn");
        this.error = find(logger, "error");
    }

    private static Method find(Object logger, String... names) {
        for (String name : names) {
            try {
                return logger.getClass().getMethod(name, String.class);
            } catch (NoSuchMethodException ignored) {
                // try the next name
            }
        }
        return null;
    }

    private void call(Method m, String message) {
        try {
            if (m != null) m.invoke(logger, message);
            else System.out.println(message);
        } catch (ReflectiveOperationException e) {
            System.out.println(message);
        }
    }

    @Override public void info(String message) { call(info, message); }
    @Override public void warn(String message) { call(warn, message); }
    @Override public void error(String message) { call(error, message); }

    @Override
    public void debug(String message) {
        if (debug.getAsBoolean()) call(info, "[debug] " + message);
    }
}
