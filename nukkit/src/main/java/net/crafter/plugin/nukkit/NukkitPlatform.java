package net.crafter.plugin.nukkit;

import cn.nukkit.Player;
import cn.nukkit.Server;
import cn.nukkit.level.Level;
import cn.nukkit.utils.Config;
import net.crafter.plugin.core.config.ConfigSource;
import net.crafter.plugin.core.platform.CrafterLog;
import net.crafter.plugin.core.platform.OnlinePlayer;
import net.crafter.plugin.core.platform.Platform;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** Cloudburst Nukkit / PowerNukkitX bindings. Every player here is a Bedrock player. */
public class NukkitPlatform implements Platform {

    private final CrafterNukkitPlugin plugin;
    private final CrafterLog log;

    public NukkitPlatform(CrafterNukkitPlugin plugin) {
        this.plugin = plugin;
        this.log = new NukkitLog(plugin, () -> plugin.getService() != null && plugin.getService().config().isDebug());
    }

    private Server server() {
        return plugin.getServer();
    }

    @Override
    public void dispatchConsole(String command, Consumer<Boolean> callback) {
        // Nukkit commands must run on the main thread; the scheduler keeps arrival order
        Runnable task = () -> {
            boolean ok;
            try {
                ok = server().dispatchCommand(server().getConsoleSender(), command);
            } catch (Throwable t) {
                log.error("[CrafterConnect] Command execution error: " + t.getMessage());
                ok = false;
            }
            callback.accept(ok);
        };
        try {
            server().getScheduler().scheduleTask(plugin, task);
        } catch (RuntimeException e) {
            // plugin disabled during shutdown
            log.error("[CrafterConnect] Command could not be scheduled: " + e.getMessage());
            callback.accept(false);
        }
    }

    Player findPlayer(String name) {
        if (name == null || name.isBlank()) return null;
        String wanted = name.trim();
        for (Player p : server().getOnlinePlayers().values()) {
            if (p.getName().equalsIgnoreCase(wanted)) return p;
        }
        return null;
    }

    @Override
    public boolean isPlayerOnline(String playerName) {
        Player p = findPlayer(playerName);
        return p != null && p.isOnline();
    }

    @Override
    public boolean isPlayerOnline(UUID uuid) {
        Player p = uuid == null ? null : server().getOnlinePlayers().get(uuid);
        return p != null && p.isOnline();
    }

    @Override
    public void sendMessage(String username, String message) {
        Player p = findPlayer(username);
        if (p != null) p.sendMessage(message);
    }

    @Override
    public void handlePurchaseResponse(String username, boolean success, String message) {
        Player player = findPlayer(username);
        if (player == null) return;
        var lang = plugin.getLanguageManager();
        if (!success) {
            player.sendMessage(lang.getMessage("prefix") + lang.getMessage("purchase_error", message));
            return;
        }
        player.sendMessage(lang.getMessage("prefix") + lang.getMessage("purchase_success", message));
        player.sendMessage(lang.getMessage("prefix") + lang.getMessage("click_to_view_chest") + "/crafter sandik");
    }

    @Override
    public String getPlatformName() {
        return server().getName() + "/" + server().getNukkitVersion();
    }

    @Override
    public String platformId() {
        return "nukkit";
    }

    @Override
    public String gameVersion() {
        String v = server().getVersion(); // "v1.20.50" on Cloudburst Nukkit
        return v != null && v.startsWith("v") ? v.substring(1) : v;
    }

    @Override
    public int onlinePlayers() {
        return server().getOnlinePlayers().size();
    }

    @Override
    public int maxPlayers() {
        return server().getMaxPlayers();
    }

    @Override
    public String serverHost() {
        String ip = server().getIp();
        return ip == null || ip.isBlank() ? null : ip;
    }

    @Override
    public int serverPort() {
        return server().getPort();
    }

    @Override
    public Path dataDirectory() {
        return plugin.getDataFolder().toPath();
    }

    @Override
    public ConfigSource loadConfig() {
        plugin.saveDefaultConfig();
        plugin.reloadConfig();
        return NukkitConfigReader.source(plugin.getConfig());
    }

    @Override
    public Map<String, String> loadMessages(String language) throws IOException {
        Map<String, String> messages = NukkitConfigReader.newMap();
        // Bundled defaults: keys added in a newer version that are missing from an old language file come from here
        String resource = "lang/" + language + ".yml";
        InputStream bundled = plugin.getResource(resource);
        if (bundled == null) bundled = plugin.getResource("lang/tr.yml");
        if (bundled != null) {
            try (InputStream in = bundled) {
                Config yaml = new Config(Config.YAML);
                yaml.load(in);
                NukkitConfigReader.readMessages(yaml, messages);
            }
        }
        File file = new File(plugin.getDataFolder(), "lang/" + language + ".yml");
        if (!file.exists() && plugin.getResource(resource) != null) {
            plugin.saveResource(resource, false);
        }
        if (file.exists()) NukkitConfigReader.readMessages(new Config(file, Config.YAML), messages);
        return messages;
    }

    @Override
    public CrafterLog log() {
        return log;
    }

    // --- Bedrock identity and protocol 3 ---

    @Override
    public boolean nativeBedrock() {
        return true;
    }

    @Override
    public String xuidOf(UUID uuid) {
        Player p = uuid == null ? null : server().getOnlinePlayers().get(uuid);
        return p == null ? null : xuid(p);
    }

    /** Xbox user id from the login chain; null for offline-mode players without Xbox authentication */
    static String xuid(Player p) {
        try {
            var data = p.getLoginChainData();
            String x = data == null ? null : data.getXUID();
            return x == null || x.isBlank() ? null : x;
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public List<OnlinePlayer> onlinePlayerList() {
        List<OnlinePlayer> list = new ArrayList<>();
        for (Player p : server().getOnlinePlayers().values()) list.add(new OnlinePlayer(p.getUniqueId(), p.getName()));
        return list;
    }

    @Override
    public Map<String, Object> statusDetails() {
        Map<String, Object> d = new LinkedHashMap<>();
        try {
            d.put("tps", Math.round(server().getTicksPerSecond() * 100.0) / 100.0);
        } catch (RuntimeException ignored) {
            // tps stays unknown
        }
        d.put("uptimeSeconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        Level level = server().getDefaultLevel();
        if (level != null) d.put("map", level.getName());
        return d;
    }
}
