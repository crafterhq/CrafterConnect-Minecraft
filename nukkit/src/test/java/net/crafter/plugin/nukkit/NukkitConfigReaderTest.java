package net.crafter.plugin.nukkit;

import cn.nukkit.utils.Config;
import net.crafter.plugin.core.config.ConfigSource;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/** The bundled config.yml and language files (shared with Paper/Spigot) must read through Nukkit's YAML loader */
class NukkitConfigReaderTest {

    private static Config load(String resource) throws Exception {
        try (InputStream in = NukkitConfigReaderTest.class.getResourceAsStream(resource)) {
            assertNotNull(in, resource);
            Config c = new Config(Config.YAML);
            c.load(in);
            return c;
        }
    }

    @Test
    void bundledConfigReadsWithTheSameDefaultsAsSpigot() throws Exception {
        ConfigSource c = NukkitConfigReader.source(load("/config.yml"));
        assertEquals("api.crafter.net.tr", c.getString("api-url", ""));
        assertEquals("", c.getString("server-token", "x"));
        assertEquals("tr", c.getString("language", ""));
        assertTrue(c.getBoolean("report-players", false));
        assertFalse(c.getBoolean("console.enabled", true));
        assertEquals(5, c.getInt("playtime.sample-minutes", 0));
        assertTrue(c.getStringList("allowed-command-prefixes").isEmpty());
        assertTrue(c.has("protocol"));
        assertFalse(c.has("no-such-key"));
        assertEquals(-1, c.getInt("max-reconnect-attempts", 0));
    }

    @Test
    void languageFilesHaveTheSameKeysAndKeepColourCodes() throws Exception {
        Map<String, String> en = NukkitConfigReader.newMap(), tr = NukkitConfigReader.newMap();
        NukkitConfigReader.readMessages(load("/lang/en.yml"), en);
        NukkitConfigReader.readMessages(load("/lang/tr.yml"), tr);
        assertFalse(en.isEmpty());
        Set<String> onlyEn = new TreeSet<>(en.keySet());
        onlyEn.removeAll(tr.keySet());
        Set<String> onlyTr = new TreeSet<>(tr.keySet());
        onlyTr.removeAll(en.keySet());
        assertTrue(onlyEn.isEmpty() && onlyTr.isEmpty(), "en only: " + onlyEn + ", tr only: " + onlyTr);
        assertTrue(en.get("prefix").startsWith("§6"), "section sign colour codes survive loading");
        assertTrue(en.containsKey("gui_chest_empty"));
    }
}
