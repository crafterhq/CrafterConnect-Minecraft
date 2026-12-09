package net.crafter.plugin.pnx;

import org.powernukkitx.Player;
import org.powernukkitx.command.Command;
import org.powernukkitx.command.CommandSender;
import org.powernukkitx.event.EventHandler;
import org.powernukkitx.event.Listener;
import org.powernukkitx.event.player.PlayerJoinEvent;
import org.powernukkitx.event.player.PlayerQuitEvent;
import org.powernukkitx.form.window.SimpleForm;
import org.powernukkitx.plugin.PluginBase;
import net.crafter.plugin.core.AdminCommand;
import net.crafter.plugin.core.CrafterConnectService;
import net.crafter.plugin.core.LanguageManager;
import net.crafter.plugin.core.MarketManager;
import net.crafter.plugin.core.model.Category;
import net.crafter.plugin.core.model.ChestItem;
import net.crafter.plugin.core.model.Product;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * CrafterConnect for PowerNukkitX 3.x (Cloudburst Nukkit, PowerNukkitX). Connection, queue and security live in the core
 * ({@link CrafterConnectService}); events, commands and the in-game store/chest forms live here. Nukkit has no
 * inventory GUI for plugins, so the store and chest use Bedrock forms instead of chest menus.
 */
public class CrafterPnxPlugin extends PluginBase implements Listener {

    private CrafterConnectService service;
    private AdminCommand adminCommand;
    private PnxPlatform platform;
    private final Set<String> pendingShopPlayers = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> pendingChestPlayers = Collections.synchronizedSet(new HashSet<>());

    @Override
    public void onEnable() {
        platform = new PnxPlatform(this);
        service = new CrafterConnectService(platform);
        adminCommand = new AdminCommand(service);
        service.marketManager().setOnUpdate(this::onMarketUpdate);
        service.marketManager().setOnChestUpdate(this::onChestUpdate);
        service.start();
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("CrafterConnect " + getDescription().getVersion() + " enabled.");
    }

    @Override
    public void onDisable() {
        if (service != null) service.stop();
    }

    public CrafterConnectService getService() { return service; }
    public LanguageManager getLanguageManager() { return service.lang(); }

    // --- Events ---

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (player.hasPermission(AdminCommand.PERMISSION) && service.updateResult() != null && service.updateResult().hasUpdate()) {
            LanguageManager lang = getLanguageManager();
            player.sendMessage(lang.getMessage("prefix") + lang.getMessage("version_warning", service.updateResult().getLatestVersion()));
        }
        service.onPlayerJoin(player.getName(), player.getUniqueId());
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        pendingShopPlayers.remove(player.getName());
        pendingChestPlayers.remove(player.getName());
        service.onPlayerQuit(player.getName(), player.getUniqueId());
    }

    // --- Commands ---

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("crafter")) return false;
        LanguageManager lang = getLanguageManager();
        AdminCommand.Sender s = new AdminCommand.Sender() {
            @Override public boolean hasPermission(String permission) { return sender.hasPermission(permission); }
            @Override public void send(String message) { sender.sendMessage(message); }
        };
        if (args.length == 0) {
            sender.sendMessage(lang.getMessage("prefix") + lang.getMessage("usage"));
            return true;
        }
        if (adminCommand.handle(s, args)) return true;

        switch (args[0].toLowerCase()) {
            case "magaza", "shop" -> openShop(sender, args);
            case "sandik", "chest" -> openChest(sender);
            default -> sender.sendMessage(lang.getMessage("prefix") + lang.getMessage("usage"));
        }
        return true;
    }

    private void openChest(CommandSender sender) {
        if (!(sender instanceof Player player)) return;
        LanguageManager lang = getLanguageManager();
        if (!player.hasPermission("crafter.chest")) {
            player.sendMessage(lang.getMessage("prefix") + lang.getMessage("no_permission"));
            return;
        }
        player.sendMessage(lang.getMessage("prefix") + lang.getMessage("chest_opening"));
        pendingChestPlayers.add(player.getName());
        service.getChest(player.getName(), player.getUniqueId());
    }

    private void openShop(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) return;
        LanguageManager lang = getLanguageManager();
        if (!player.hasPermission("crafter.shop")) {
            player.sendMessage(lang.getMessage("prefix") + lang.getMessage("no_permission"));
            return;
        }
        MarketManager market = service.marketManager();
        if (!market.isLoaded()) {
            pendingShopPlayers.add(player.getName());
            player.sendMessage(lang.getMessage("prefix") + lang.getMessage("shop_loading"));
            service.getProducts();
            return;
        }
        if (args.length > 1) {
            String catId = args[1];
            if (market.getCategories().stream().anyMatch(c -> c.getId().equalsIgnoreCase(catId))) {
                showProducts(player, catId);
            } else {
                player.sendMessage(lang.getMessage("prefix") + lang.getMessage("category_not_found", catId));
            }
        } else {
            showCategories(player);
        }
    }

    // --- Forms ---

    private void showCategories(Player player) {
        LanguageManager lang = getLanguageManager();
        SimpleForm form = new SimpleForm(lang.getMessage("gui_shop_categories"), "");
        for (Category c : new ArrayList<>(service.marketManager().getCategories())) {
            String id = c.getId();
            form.addButton(lang.getMessage("gui_category_name", c.getName()), p -> showProducts(p, id));
        }
        form.send(player);
    }

    private void showProducts(Player player, String categoryId) {
        LanguageManager lang = getLanguageManager();
        SimpleForm form = new SimpleForm(lang.getMessage("gui_shop_products"), "");
        for (Product product : service.marketManager().getProducts()) {
            if (product.getCategoryId() == null || !product.getCategoryId().equals(categoryId)) continue;
            String text = lang.getMessage("gui_product_name", product.getName())
                    + "\n" + lang.getMessage("gui_product_price", String.format("%.2f", product.getPrice()));
            form.addButton(text, p -> {
                p.sendMessage(lang.getMessage("prefix") + lang.getMessage("purchase_processing", product.getName()));
                service.purchaseProduct(p.getName(), p.getUniqueId(), product.getId());
            });
        }
        form.addButton(lang.getMessage("gui_back_button"), this::showCategories);
        form.send(player);
    }

    private void showChest(Player player) {
        LanguageManager lang = getLanguageManager();
        List<ChestItem> items = new ArrayList<>();
        for (ChestItem item : service.marketManager().getPlayerChest(player.getName())) {
            if (!item.isUsed()) items.add(item);
        }
        SimpleForm form = new SimpleForm(lang.getMessage("gui_chest_title"),
                items.isEmpty() ? lang.getMessage("gui_chest_empty") : "");
        for (ChestItem item : items) {
            String status = lang.getMessage("gui_chest_status", lang.getMessage("gui_chest_status_pending"));
            form.addButton(lang.getMessage("gui_chest_item_name", item.getName()) + "\n" + status, p -> {
                p.sendMessage(lang.getMessage("prefix") + lang.getMessage("item_using", item.getName()));
                service.useChestItem(p.getName(), p.getUniqueId(), item.getId());
            });
        }
        form.send(player);
    }

    // --- Core callbacks (any thread): forms are shown on the main thread ---

    private void onMarketUpdate() {
        for (String name : List.copyOf(pendingShopPlayers)) {
            Player player = platform.findPlayer(name);
            if (player != null) getServer().getScheduler().scheduleTask(this, () -> showCategories(player));
        }
        pendingShopPlayers.clear();
    }

    private void onChestUpdate(String username, List<ChestItem> items) {
        if (!pendingChestPlayers.remove(username)) return;
        Player player = platform.findPlayer(username);
        if (player != null) getServer().getScheduler().scheduleTask(this, () -> showChest(player));
    }
}
