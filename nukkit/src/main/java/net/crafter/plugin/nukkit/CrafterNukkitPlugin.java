package net.crafter.plugin.nukkit;

import cn.nukkit.Player;
import cn.nukkit.command.Command;
import cn.nukkit.command.CommandSender;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.Listener;
import cn.nukkit.event.player.PlayerFormRespondedEvent;
import cn.nukkit.event.player.PlayerJoinEvent;
import cn.nukkit.event.player.PlayerQuitEvent;
import cn.nukkit.form.element.ElementButton;
import cn.nukkit.form.response.FormResponseSimple;
import cn.nukkit.form.window.FormWindowSimple;
import cn.nukkit.plugin.PluginBase;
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
 * CrafterConnect for Nukkit (Cloudburst Nukkit, PowerNukkitX). Connection, queue and security live in the core
 * ({@link CrafterConnectService}); events, commands and the in-game store/chest forms live here. Nukkit has no
 * inventory GUI for plugins, so the store and chest use Bedrock forms instead of chest menus.
 */
public class CrafterNukkitPlugin extends PluginBase implements Listener {

    private CrafterConnectService service;
    private AdminCommand adminCommand;
    private NukkitPlatform platform;
    private final FormRouter forms = new FormRouter();
    private final Set<String> pendingShopPlayers = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> pendingChestPlayers = Collections.synchronizedSet(new HashSet<>());

    @Override
    public void onEnable() {
        platform = new NukkitPlatform(this);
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
        forms.forget(player.getUniqueId());
        pendingShopPlayers.remove(player.getName());
        pendingChestPlayers.remove(player.getName());
        service.onPlayerQuit(player.getName(), player.getUniqueId());
    }

    @EventHandler
    public void onFormResponded(PlayerFormRespondedEvent event) {
        int button = -1;
        if (!event.wasClosed() && event.getResponse() instanceof FormResponseSimple simple) {
            button = simple.getClickedButtonId();
        }
        forms.dispatch(event.getPlayer().getUniqueId(), event.getFormID(), button);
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

    private void show(Player player, FormWindowSimple form, java.util.function.IntConsumer onButton) {
        int id = player.showFormWindow(form);
        forms.register(player.getUniqueId(), id, onButton);
    }

    private void showCategories(Player player) {
        LanguageManager lang = getLanguageManager();
        List<Category> categories = new ArrayList<>(service.marketManager().getCategories());
        FormWindowSimple form = new FormWindowSimple(lang.getMessage("gui_shop_categories"), "");
        for (Category c : categories) form.addButton(new ElementButton(lang.getMessage("gui_category_name", c.getName())));
        show(player, form, i -> {
            if (i < categories.size()) showProducts(player, categories.get(i).getId());
        });
    }

    private void showProducts(Player player, String categoryId) {
        LanguageManager lang = getLanguageManager();
        List<Product> products = new ArrayList<>();
        for (Product p : service.marketManager().getProducts()) {
            if (p.getCategoryId() != null && p.getCategoryId().equals(categoryId)) products.add(p);
        }
        FormWindowSimple form = new FormWindowSimple(lang.getMessage("gui_shop_products"), "");
        for (Product p : products) {
            StringBuilder text = new StringBuilder(lang.getMessage("gui_product_name", p.getName()));
            text.append('\n').append(lang.getMessage("gui_product_price", String.format("%.2f", p.getPrice())));
            form.addButton(new ElementButton(text.toString()));
        }
        form.addButton(new ElementButton(lang.getMessage("gui_back_button")));
        show(player, form, i -> {
            if (i == products.size()) {
                showCategories(player);
                return;
            }
            if (i > products.size()) return;
            Product product = products.get(i);
            player.sendMessage(lang.getMessage("prefix") + lang.getMessage("purchase_processing", product.getName()));
            service.purchaseProduct(player.getName(), player.getUniqueId(), product.getId());
        });
    }

    private void showChest(Player player) {
        LanguageManager lang = getLanguageManager();
        List<ChestItem> items = new ArrayList<>();
        for (ChestItem item : service.marketManager().getPlayerChest(player.getName())) {
            if (!item.isUsed()) items.add(item);
        }
        FormWindowSimple form = new FormWindowSimple(lang.getMessage("gui_chest_title"), items.isEmpty() ? lang.getMessage("gui_chest_empty") : "");
        for (ChestItem item : items) {
            String status = lang.getMessage("gui_chest_status", lang.getMessage("gui_chest_status_pending"));
            form.addButton(new ElementButton(lang.getMessage("gui_chest_item_name", item.getName()) + "\n" + status));
        }
        show(player, form, i -> {
            if (i >= items.size()) return;
            ChestItem item = items.get(i);
            player.sendMessage(lang.getMessage("prefix") + lang.getMessage("item_using", item.getName()));
            service.useChestItem(player.getName(), player.getUniqueId(), item.getId());
        });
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
