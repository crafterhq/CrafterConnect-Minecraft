package net.crafter.plugin.pnx;

import org.powernukkitx.utils.Config;
import org.powernukkitx.utils.ConfigSection;
import net.crafter.plugin.core.config.ConfigSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Adapters from Nukkit's {@link Config} to the core's {@link ConfigSource} and message map */
final class PnxConfigReader {
    private PnxConfigReader() {}

    static ConfigSource source(Config c) {
        return new ConfigSource() {
            @Override public boolean has(String key) { return c.exists(key); }
            @Override public String getString(String key, String def) {
                Object v = c.get(key);
                return v == null ? def : String.valueOf(v);
            }
            @Override public int getInt(String key, int def) {
                Object v = c.get(key);
                if (v instanceof Number n) return n.intValue();
                if (v == null) return def;
                try {
                    return Integer.parseInt(String.valueOf(v).trim());
                } catch (NumberFormatException e) {
                    return def;
                }
            }
            @Override public boolean getBoolean(String key, boolean def) {
                Object v = c.get(key);
                if (v instanceof Boolean b) return b;
                if (v == null) return def;
                return Boolean.parseBoolean(String.valueOf(v).trim());
            }
            @Override public List<String> getStringList(String key) {
                Object v = c.get(key);
                if (!(v instanceof List<?> list)) return List.of();
                return list.stream().filter(e -> e != null).map(String::valueOf).toList();
            }
        };
    }

    /** Reads the {@code messages:} section of a language file into {@code out} (later calls override earlier ones) */
    static void readMessages(Config yaml, Map<String, String> out) {
        ConfigSection section = yaml.getSection("messages");
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            Object v = section.get(key);
            if (v != null) out.put(key, String.valueOf(v));
        }
    }

    static Map<String, String> newMap() {
        return new HashMap<>();
    }
}
