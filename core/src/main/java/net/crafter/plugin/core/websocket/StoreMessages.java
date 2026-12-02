package net.crafter.plugin.core.websocket;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import net.crafter.plugin.core.LanguageManager;
import net.crafter.plugin.core.MarketManager;
import net.crafter.plugin.core.PlayerManager;
import net.crafter.plugin.core.StatisticsManager;
import net.crafter.plugin.core.model.Category;
import net.crafter.plugin.core.model.ChestItem;
import net.crafter.plugin.core.model.PlayerData;
import net.crafter.plugin.core.model.Product;
import net.crafter.plugin.core.model.StatisticsData;
import net.crafter.plugin.core.platform.CrafterLog;
import net.crafter.plugin.core.platform.Platform;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * In-game store, player info and statistics bodies, shared by every transport. Protocol 2 pushes them as
 * {@code {type, payload}} messages, the HTTP fallback returns the same messages from {@code POST /plugin/v2/events},
 * and protocol 3 returns the payloads as {@code store.*} / {@code player.info} request results.
 */
public final class StoreMessages {

    /** After a purchase or a used chest item the chest and the balance are refreshed */
    public interface Refresh {
        void afterChange(String username);
    }

    private final Platform platform;
    private final PlayerManager players;
    private final MarketManager market;
    private final StatisticsManager statistics;
    private final Supplier<LanguageManager> language;
    private final CrafterLog log;
    private final Gson gson = new Gson();

    public StoreMessages(Platform platform, PlayerManager players, MarketManager market, StatisticsManager statistics,
                         Supplier<LanguageManager> language) {
        this.platform = platform;
        this.players = players;
        this.market = market;
        this.statistics = statistics;
        this.language = language;
        this.log = platform.log();
    }

    /**
     * Applies one protocol 2 message ({@code player_info}, {@code products_list}, {@code chest_content},
     * {@code purchase_response}, {@code use_item_response}, {@code statistics}). False when the type is not one of them.
     */
    public boolean dispatch(JsonObject message, Refresh refresh) {
        if (message == null) return false;
        String type = str(message, "type");
        if (type == null) return false;
        JsonObject payload = obj(message, "payload");
        switch (type.toLowerCase(Locale.ROOT)) {
            case "player_info" -> playerInfo(payload);
            case "products_list" -> products(payload);
            case "chest_content" -> chest(payload);
            case "purchase_response" -> purchase(payload, refresh);
            case "use_item_response" -> useItem(payload, refresh);
            case "statistics" -> statistics(obj(message, "data"));
            default -> {
                return false;
            }
        }
        return true;
    }

    public void playerInfo(JsonObject payload) {
        if (payload == null) return;
        PlayerData data = gson.fromJson(payload, PlayerData.class);
        players.updatePlayer(data);
    }

    public void statistics(JsonObject data) {
        if (data == null) return;
        StatisticsData stats = gson.fromJson(data, StatisticsData.class);
        if (stats != null) statistics.updateStats(stats);
    }

    public void products(JsonObject payload) {
        if (payload == null) return;
        List<Product> products = gson.fromJson(payload.get("products"), new TypeToken<List<Product>>() {}.getType());
        List<Category> categories = gson.fromJson(payload.get("categories"), new TypeToken<List<Category>>() {}.getType());
        if (products == null) products = new ArrayList<>();
        if (categories == null) categories = new ArrayList<>();
        market.updateMarket(products, categories);
        log.debug("[CrafterConnect] Market updated: " + products.size() + " products, " + categories.size() + " categories.");
    }

    public void chest(JsonObject payload) {
        String username = str(payload, "username");
        if (username == null) return;
        List<ChestItem> items = gson.fromJson(payload.get("items"), new TypeToken<List<ChestItem>>() {}.getType());
        market.updatePlayerChest(username, items == null ? new ArrayList<>() : items);
    }

    public void purchase(JsonObject payload, Refresh refresh) {
        String username = str(payload, "username");
        if (username == null) return;
        boolean success = bool(payload, "success");
        String msg = Objects.requireNonNullElse(str(payload, "message"), "");
        if (success && refresh != null) refresh.afterChange(username);
        platform.handlePurchaseResponse(username, success, msg);
    }

    public void useItem(JsonObject payload, Refresh refresh) {
        String username = str(payload, "username");
        if (username == null) return;
        boolean success = bool(payload, "success");
        String msg = Objects.requireNonNullElse(str(payload, "message"), "");
        LanguageManager lang = language.get();
        if (success) {
            if (refresh != null) refresh.afterChange(username);
            platform.sendMessage(username, lang.getMessage("prefix") + lang.getMessage("item_used_success", msg));
        } else {
            platform.sendMessage(username, lang.getMessage("prefix") + lang.getMessage("item_used_error", msg));
        }
    }

    /** A purchase that could not reach Crafter (not connected, timeout): the player gets the error message */
    public void purchaseFailed(String username, String reason) {
        platform.handlePurchaseResponse(username, false, reason == null ? "" : reason);
    }

    /** A chest item that could not be used because Crafter could not be reached */
    public void useItemFailed(String username, String reason) {
        LanguageManager lang = language.get();
        platform.sendMessage(username, lang.getMessage("prefix") + lang.getMessage("item_used_error", reason == null ? "" : reason));
    }

    static String str(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive()) return null;
        return obj.get(key).getAsString();
    }

    private static JsonObject obj(JsonObject obj, String key) {
        JsonElement value = obj == null ? null : obj.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static boolean bool(JsonObject obj, String key) {
        JsonElement value = obj == null ? null : obj.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean() && value.getAsBoolean();
    }
}
