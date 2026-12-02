package net.crafter.plugin.core.websocket;

import com.google.gson.JsonObject;
import net.crafter.plugin.core.model.PlayerIdentity;

/**
 * The plugin's link to Crafter, whatever the transport: protocol 3 WebSocket, HTTP long-poll fallback or the
 * protocol 2 WebSocket ({@link CrafterWebSocketClient}). {@code CrafterConnectService} only talks to this.
 */
public interface CrafterConnection {

    void start();

    void shutdown();

    /** Connected and authenticated (protocol 3: welcomed or HTTP mode reachable) */
    boolean isConnected();

    /** The token was rejected: nothing is retried until the connect command runs again */
    boolean isStopped();

    /** Last error code (server_token_invalid …), null if none */
    String lastError();

    /** Transport shown by {@code /crafter status}: websocket-v3, http, websocket-v2, connecting or stopped */
    String transport();

    void onPlayerJoin(String username, PlayerIdentity identity);

    void onPlayerQuit(String username, PlayerIdentity identity);

    void getProducts();

    void purchaseProduct(String username, PlayerIdentity identity, String productId);

    void getChest(String username, PlayerIdentity identity);

    void useChestItem(String username, PlayerIdentity identity, String chestItemId);

    /** Playtime samples (#529); false if they cannot be sent now */
    boolean sendPlayerStats(JsonObject data);
}
