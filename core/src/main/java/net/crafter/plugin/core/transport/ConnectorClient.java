package net.crafter.plugin.core.transport;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.crafter.plugin.core.BuildInfo;
import net.crafter.plugin.core.LanguageManager;
import net.crafter.plugin.core.MarketManager;
import net.crafter.plugin.core.PlayerManager;
import net.crafter.plugin.core.StatisticsManager;
import net.crafter.plugin.core.config.CrafterConfig;
import net.crafter.plugin.core.connect.HttpTransport;
import net.crafter.plugin.core.connect.ServerInfo;
import net.crafter.plugin.core.delivery.CommandProcessor;
import net.crafter.plugin.core.delivery.CommandStore;
import net.crafter.plugin.core.model.PendingCommand;
import net.crafter.plugin.core.model.PlayerIdentity;
import net.crafter.plugin.core.platform.CrafterLog;
import net.crafter.plugin.core.platform.OnlinePlayer;
import net.crafter.plugin.core.platform.Platform;
import net.crafter.plugin.core.websocket.CrafterConnection;
import net.crafter.plugin.core.websocket.CrafterWebSocketClient;
import net.crafter.plugin.core.websocket.StoreMessages;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Crafter connection over WebSocket protocol 3 (#697, backend docs/architecture/game-connectors.md sections 9 and 10),
 * with the HTTP long-poll fallback (sections 4.3-4.5) and the protocol 2 WebSocket for backends without protocol 3.
 *
 * <ul>
 *   <li>{@code hello} with the capabilities Minecraft answers: {@code players}, {@code player_online},
 *   {@code server_status}, {@code store}, {@code player_stats} (Paper/Spigot with playtime on) and {@code console}
 *   (only with {@code console.enabled: true}). Online-only push while player events are reported.</li>
 *   <li>Commands go through {@link CommandProcessor}: the persisted journal and in-flight set in
 *   {@code data/commands.json} make every {@code commandId} run at most once; acks leave the persisted outbox only on
 *   {@code response.ok} and go into the next {@code hello.resume} after a disconnect.</li>
 *   <li>Socket and timer threads never touch the game: commands run on the delivery thread, which hands them to the
 *   platform's main thread (Folia: global region scheduler).</li>
 * </ul>
 * The token is only sent in the {@code Authorization} header and never logged.
 */
public final class ConnectorClient implements CrafterConnection, WebSocketSession.Host, TransportManager.Driver {

    static final String GAME = BuildInfo.GAME;
    static final int MAX_SNAPSHOT_PLAYERS = 1000;
    static final int MAX_CONSOLE_LINES = 200;
    static final int MAX_CONSOLE_BYTES = 16 * 1024;

    private final CrafterConfig config;
    private final Platform platform;
    private final CommandProcessor processor;
    private final StatisticsManager statistics;
    private final PlayerManager players;
    private final MarketManager market;
    private final Supplier<LanguageManager> language;
    private final Supplier<ServerInfo> serverInfo;
    private final BiFunction<String, UUID, PlayerIdentity> identities;
    private final CrafterWebSocketClient.Listener listener;
    private final Timings timings;
    private final CrafterLog log;
    private final AckOutbox outbox;
    private final StoreMessages store;
    private final HttpApi api;
    private final HttpClient wsHttp;
    private final Gson gson = new Gson();
    private final AtomicBoolean httpFlushScheduled = new AtomicBoolean();
    private final AtomicBoolean revokeOnce = new AtomicBoolean();
    private final Object startLock = new Object();

    private final CommandProcessor.Sender batchedSender = new CommandProcessor.Sender() {
        @Override public boolean send(CommandStore.Outgoing outgoing) { return false; }
        @Override public boolean batched() { return true; }
        @Override public void outboxChanged() { scheduleAckFlush(); }
    };

    private ScheduledExecutorService timer;
    private ExecutorService delivery;
    private ExecutorService net;
    private TransportManager manager;

    private volatile WebSocketSession session;
    private volatile Welcome welcome;
    private volatile boolean httpActive;
    private volatile boolean httpReachable;
    private volatile boolean httpHelloDone;
    private volatile long lastHttpHeartbeat;
    private volatile CrafterWebSocketClient protocol2;
    private volatile boolean revoked;
    private volatile String lastError;

    public ConnectorClient(CrafterConfig config, Platform platform, CommandProcessor processor, StatisticsManager statistics,
                           PlayerManager players, MarketManager market, Supplier<LanguageManager> language,
                           Supplier<ServerInfo> serverInfo, BiFunction<String, UUID, PlayerIdentity> identities,
                           HttpTransport http, CrafterWebSocketClient.Listener listener, Timings timings) {
        this.config = config;
        this.platform = platform;
        this.processor = processor;
        this.statistics = statistics;
        this.players = players;
        this.market = market;
        this.language = language;
        this.serverInfo = serverInfo;
        this.identities = identities;
        this.listener = listener;
        this.timings = timings == null ? Timings.defaults() : timings;
        this.log = platform.log();
        this.outbox = new AckOutbox(processor.store());
        this.store = new StoreMessages(platform, players, market, statistics, language);
        this.api = new HttpApi(config.httpBase(), config.getServerToken(), http);
        this.wsHttp = HttpClient.newBuilder().connectTimeout(this.timings.connectTimeout).build();
    }

    static URI webSocketUri(CrafterConfig config) {
        return URI.create(config.wsBase() + "/website/plugin/wss?protocol=" + BuildInfo.PROTOCOL_V3);
    }

    // --- Lifecycle ---

    @Override
    public void start() {
        synchronized (startLock) {
            if (manager != null) return;
            timer = Executors.newSingleThreadScheduledExecutor(daemon("crafter-timer"));
            delivery = Executors.newSingleThreadExecutor(daemon("crafter-delivery"));
            net = Executors.newSingleThreadExecutor(daemon("crafter-net"));
            processor.setSender(batchedSender);
            log.info("[CrafterConnect] Connecting to " + config.wsBase() + " (protocol 3, server token "
                    + tokenPrefix(config.getServerToken()) + ")...");
            manager = new TransportManager(this, timings);
            manager.start();
            timer.scheduleWithFixedDelay(() -> submit(net, this::refreshStatistics), timings.statisticsRefresh.toMillis(),
                    timings.statisticsRefresh.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public void shutdown() {
        TransportManager m;
        synchronized (startLock) {
            m = manager;
            manager = null;
        }
        if (m != null) m.stop();
        stopProtocol2();
        processor.setSender(null);
        if (timer != null) timer.shutdownNow();
        if (delivery != null) delivery.shutdown();
        if (net != null) net.shutdownNow();
        session = null;
        httpActive = false;
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    /** {@code cct_Ab12}: the only part of the token that may appear in logs */
    static String tokenPrefix(String token) {
        return token == null || token.length() < 8 ? "cct_" : token.substring(0, 8);
    }

    // --- State ---

    @Override
    public boolean isConnected() {
        CrafterWebSocketClient p2 = protocol2;
        if (p2 != null) return p2.isConnected();
        WebSocketSession s = session;
        if (s != null && s.isWelcomed()) return true;
        return httpActive && httpReachable;
    }

    @Override
    public boolean isStopped() {
        return revoked;
    }

    @Override
    public String lastError() {
        CrafterWebSocketClient p2 = protocol2;
        return p2 != null && p2.lastError() != null ? p2.lastError() : lastError;
    }

    @Override
    public String transport() {
        if (revoked) return TransportManager.MODE_STOPPED;
        TransportManager m = manager;
        return m == null ? TransportManager.MODE_STOPPED : m.mode();
    }

    @Override
    public boolean isRevoked() {
        return revoked;
    }

    @Override
    public void revokedByBackend() {
        if (!revokeOnce.compareAndSet(false, true)) return;
        revoked = true;
        lastError = "server_token_invalid";
        log.error("[CrafterConnect] The server token is no longer valid. Create a new code in the dashboard and run "
                + "/crafter connect <code>.");
        if (listener != null) listener.onTokenRejected(null);
    }

    @Override
    public CrafterLog log() {
        return log;
    }

    // --- WebSocket session (Host) ---

    @Override
    public WebSocketSession newSession() {
        return new WebSocketSession(this, wsHttp, webSocketUri(config), config.getServerToken(),
                "CrafterConnect/" + BuildInfo.version() + " (" + platform.platformId() + ")", outbox, timer, timings);
    }

    @Override
    public JsonObject helloData() {
        ServerInfo info = serverInfo.get();
        JsonObject data = new JsonObject();
        JsonObject protocol = new JsonObject();
        protocol.addProperty("min", BuildInfo.PROTOCOL_V3);
        protocol.addProperty("max", BuildInfo.PROTOCOL_V3);
        data.add("protocol", protocol);
        data.addProperty("game", GAME);
        data.addProperty("platform", info.platform());
        data.addProperty("pluginVersion", info.pluginVersion());
        if (info.gameVersion() != null) data.addProperty("gameVersion", info.gameVersion());
        if (info.maxPlayers() > 0) data.addProperty("maxPlayers", info.maxPlayers());
        if (info.floodgatePrefix() != null && !info.floodgatePrefix().isEmpty()) {
            data.addProperty("floodgatePrefix", info.floodgatePrefix());
        }
        data.addProperty("transport", "ws");
        JsonArray capabilities = new JsonArray();
        capabilities().forEach(capabilities::add);
        data.add("capabilities", capabilities);
        data.addProperty("onlineOnly", onlineOnly());
        return data;
    }

    /** Capabilities this server implements (section 9.10); only these are declared */
    List<String> capabilities() {
        List<String> list = new ArrayList<>();
        if (config.isReportPlayers()) list.add("players");
        list.add("player_online");
        list.add("server_status");
        list.add("store");
        if (platform.supportsPlayerStats() && config.isPlaytimeEnabled()) list.add("player_stats");
        if (config.isConsoleEnabled() && platform.supportsConsoleCapture()) list.add("console");
        return list;
    }

    /** Online-only push needs player events; behind a proxy with report-players off every command is pushed */
    boolean onlineOnly() {
        return config.isReportPlayers();
    }

    @Override
    public void welcomed(WebSocketSession s, Welcome w) {
        session = s;
        welcome = w;
        lastError = null;
        processor.setSender(batchedSender);
        log.info("[CrafterConnect] Connected over WebSocket protocol 3"
                + (w.serverId() != null ? " (server " + w.serverId() + ")" : "") + ".");
        authenticated(new CrafterWebSocketClient.AuthInfo(w.websiteId(), w.serverId(), w.identityType(),
                w.allowedCommandPrefixes()));
        if (w.accepted("players")) s.sendEvent("players.snapshot", snapshot());
        submit(net, () -> {
            refreshStatistics();
            for (OnlinePlayer p : platform.onlinePlayerList()) {
                PlayerIdentity id = identityOf(p);
                awaitQuietly(requestPlayerInfo(p.name(), id));
                awaitQuietly(chestRequest(p.name(), id));
            }
        });
    }

    private void authenticated(CrafterWebSocketClient.AuthInfo info) {
        if (listener != null) listener.onAuthenticated(info);
    }

    @Override
    public void sessionEnded(WebSocketSession s) {
        if (session == s) {
            session = null;
            if (listener != null) listener.onDisconnected();
        }
    }

    @Override
    public void commandPushed(WebSocketSession s, JsonObject command) {
        submit(delivery, () -> handleCommand(command));
    }

    /** One command from either transport; runs on the delivery thread */
    void handleCommand(JsonObject data) {
        String commandId = Json.str(data, "commandId");
        JsonElement connector = data.get("connector");
        if (connector != null && !connector.isJsonNull()) {
            // Bridge connector actions (#412) are not console commands
            processor.reject(commandId, CommandProcessor.REASON_CONNECTOR_UNSUPPORTED);
            return;
        }
        PendingCommand pc;
        try {
            pc = gson.fromJson(data, PendingCommand.class);
        } catch (RuntimeException invalid) {
            log.warn("[CrafterConnect] Ignored an unreadable command" + (commandId == null ? "" : " (" + commandId + ")") + ".");
            return;
        }
        if (pc == null || pc.getCommand() == null) return;
        pc.setQueuedAt(0);
        processor.onCommand(pc);
    }

    @Override
    public void eventReceived(WebSocketSession s, String name, JsonObject data) {
        if ("settings.updated".equals(name)) {
            Welcome w = welcome;
            JsonArray list = Json.arr(Json.obj(data, "settings"), "allowedCommandPrefixes");
            if (list == null || w == null) return;
            List<String> prefixes = new ArrayList<>();
            for (JsonElement e : list) if (e.isJsonPrimitive()) prefixes.add(e.getAsString());
            if (listener != null) {
                listener.onAuthenticated(new CrafterWebSocketClient.AuthInfo(w.websiteId(), w.serverId(), w.identityType(), prefixes));
            }
            return;
        }
        log.debug("[CrafterConnect] Ignored event " + name + ".");
    }

    @Override
    public JsonObject pingData() {
        JsonObject data = new JsonObject();
        data.addProperty("online", platform.onlinePlayers());
        data.addProperty("maxPlayers", platform.maxPlayers());
        return data;
    }

    // --- Backend → plugin requests (section 9.9) ---

    @Override
    public CompletableFuture<JsonObject> requestReceived(WebSocketSession s, String method, JsonObject data) {
        Welcome w = welcome;
        return switch (method) {
            case "player.online" -> supply(() -> playerOnline(data));
            case "players.list" -> supply(this::playersList);
            case "server.status" -> supply(this::serverStatus);
            case "console.exec" -> capabilities().contains("console") && (w == null || w.accepted("console"))
                    ? consoleExec(data)
                    : CompletableFuture.<JsonObject>failedFuture(new RequestFailedException(RequestFailedException.CAPABILITY_MISSING, "console"));
            default -> CompletableFuture.<JsonObject>failedFuture(new RequestFailedException(RequestFailedException.UNKNOWN_METHOD,
                    method + " is not supported"));
        };
    }

    private CompletableFuture<JsonObject> supply(Supplier<JsonObject> work) {
        try {
            return CompletableFuture.supplyAsync(work, net);
        } catch (RejectedExecutionException shuttingDown) {
            return CompletableFuture.failedFuture(new RequestFailedException(RequestFailedException.NOT_CONNECTED, null));
        }
    }

    JsonObject playerOnline(JsonObject data) {
        JsonObject identity = Json.obj(data, "identity");
        String type = Json.str(identity, "type");
        String value = Json.str(identity, "value");
        if (value == null || value.isBlank()) {
            throw new RequestFailedException(RequestFailedException.INVALID_PARAMS, "identity required");
        }
        JsonObject result = new JsonObject();
        for (OnlinePlayer p : platform.onlinePlayerList()) {
            boolean match = PlayerIdentity.MINECRAFT_UUID.equals(type)
                    ? p.uuid() != null && normalizeUuid(p.uuid().toString()).equals(normalizeUuid(value))
                    : value.equalsIgnoreCase(p.name()) || value.equalsIgnoreCase(identityOf(p).getValue());
            if (match) {
                result.addProperty("online", true);
                result.addProperty("name", p.name());
                return result;
            }
        }
        result.addProperty("online", false);
        return result;
    }

    JsonObject playersList() {
        return snapshot();
    }

    JsonObject serverStatus() {
        JsonObject result = new JsonObject();
        result.addProperty("online", platform.onlinePlayers());
        result.addProperty("maxPlayers", platform.maxPlayers());
        String version = platform.gameVersion();
        if (version != null) result.addProperty("gameVersion", version);
        try {
            result.addProperty("uptimeSeconds", java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        } catch (RuntimeException | LinkageError unavailable) {
            // optional field
        }
        for (Map.Entry<String, Object> e : platform.statusDetails().entrySet()) {
            Object v = e.getValue();
            if (v instanceof Number n) result.addProperty(e.getKey(), n);
            else if (v != null) result.addProperty(e.getKey(), v.toString());
        }
        return result;
    }

    /** {@code console.exec}: same input rules as deliveries (no line breaks or control characters) */
    CompletableFuture<JsonObject> consoleExec(JsonObject data) {
        String raw = Json.str(data, "command");
        String command = raw == null ? "" : raw.trim();
        while (command.startsWith("/")) command = command.substring(1).trim();
        if (command.isEmpty() || command.length() > 1000 || hasControlCharacter(command)) {
            return CompletableFuture.failedFuture(new RequestFailedException(RequestFailedException.INVALID_PARAMS, "invalid command"));
        }
        log.info("[CrafterConnect] Running a console command from the dashboard: " + command);
        CompletableFuture<JsonObject> result = new CompletableFuture<>();
        try {
            platform.executeConsole(command, lines -> {
                if (lines == null) {
                    result.completeExceptionally(new RequestFailedException(RequestFailedException.FAILED, "command failed"));
                    return;
                }
                result.complete(consoleOutput(lines));
            });
        } catch (RuntimeException error) {
            result.completeExceptionally(new RequestFailedException(RequestFailedException.FAILED, error.getClass().getSimpleName()));
        }
        return result;
    }

    static JsonObject consoleOutput(List<String> lines) {
        JsonArray output = new JsonArray();
        int bytes = 0;
        boolean truncated = false;
        for (String line : lines) {
            String text = line == null ? "" : stripColors(line);
            int size = text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1;
            if (output.size() >= MAX_CONSOLE_LINES || bytes + size > MAX_CONSOLE_BYTES) {
                truncated = true;
                break;
            }
            output.add(text);
            bytes += size;
        }
        JsonObject result = new JsonObject();
        result.add("output", output);
        result.addProperty("truncated", truncated);
        return result;
    }

    static boolean hasControlCharacter(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7F || c == ' ' || c == ' ' || c == '\u0085') return true;
        }
        return false;
    }

    private static String stripColors(String text) {
        return text.replaceAll("(?i)§[0-9A-FK-ORX]", "");
    }

    // --- Player events ---

    private PlayerIdentity identityOf(OnlinePlayer p) {
        PlayerIdentity id = identities.apply(p.name(), p.uuid());
        return id != null ? id : new PlayerIdentity(PlayerIdentity.MINECRAFT_JAVA, p.name());
    }

    private static JsonObject playerRef(String username, PlayerIdentity identity) {
        PlayerIdentity id = identity != null ? identity : new PlayerIdentity(PlayerIdentity.MINECRAFT_JAVA, username);
        JsonObject ref = new JsonObject();
        JsonObject obj = new JsonObject();
        obj.addProperty("type", id.getType());
        obj.addProperty("value", id.getValue());
        if (id.getXuid() != null) obj.addProperty("xuid", id.getXuid());
        ref.add("identity", obj);
        ref.addProperty("name", username);
        return ref;
    }

    /** Protocol 2 / HTTP body: {@code {username, identity}} */
    private static JsonObject legacyBody(String username, PlayerIdentity identity) {
        JsonObject body = playerRef(username, identity);
        body.remove("name");
        body.addProperty("username", username);
        return body;
    }

    /** {@code players.snapshot} / {@code players.list} body */
    JsonObject snapshot() {
        JsonArray list = new JsonArray();
        for (OnlinePlayer p : platform.onlinePlayerList()) {
            if (list.size() >= MAX_SNAPSHOT_PLAYERS) break;
            list.add(playerRef(p.name(), identityOf(p)));
        }
        JsonObject data = new JsonObject();
        data.add("players", list);
        data.addProperty("maxPlayers", platform.maxPlayers());
        return data;
    }

    @Override
    public void onPlayerJoin(String username, PlayerIdentity identity) {
        CrafterWebSocketClient p2 = protocol2;
        if (p2 != null) {
            p2.onPlayerJoin(username, identity);
            return;
        }
        WebSocketSession s = session;
        if (s != null && s.isWelcomed()) {
            if (config.isReportPlayers() && s.welcome().accepted("players")) s.sendEvent("player.join", playerRef(username, identity));
            requestPlayerInfo(username, identity);
            getChest(username, identity);
        } else if (httpActive) {
            String event = config.isReportPlayers() ? "player_join" : null;
            submit(net, () -> {
                if (event != null) postEvents(List.of(HttpApi.event(event, legacyBody(username, identity))));
                else awaitQuietly(requestPlayerInfo(username, identity));
                awaitQuietly(chestRequest(username, identity));
            });
        }
    }

    @Override
    public void onPlayerQuit(String username, PlayerIdentity identity) {
        CrafterWebSocketClient p2 = protocol2;
        if (p2 != null) {
            p2.onPlayerQuit(username, identity);
            return;
        }
        if (!config.isReportPlayers()) return;
        WebSocketSession s = session;
        if (s != null && s.isWelcomed()) {
            if (s.welcome().accepted("players")) s.sendEvent("player.quit", playerRef(username, identity));
        } else if (httpActive) {
            submit(net, () -> postEvents(List.of(HttpApi.event("player_left", legacyBody(username, identity)))));
        }
    }

    // --- Store (plugin → backend requests) ---

    /**
     * Plugin → backend request over the WebSocket, or the matching {@code POST /plugin/v2/events} call in HTTP mode.
     * The result is the protocol 2 reply payload.
     */
    CompletableFuture<JsonObject> call(String method, JsonObject data) {
        WebSocketSession s = session;
        if (s != null && s.isWelcomed()) return s.request(method, data);
        if (httpActive) {
            try {
                return CompletableFuture.supplyAsync(() -> httpRequest(method, data), net);
            } catch (RejectedExecutionException shuttingDown) {
                // fall through
            }
        }
        return CompletableFuture.failedFuture(new RequestFailedException(RequestFailedException.NOT_CONNECTED, null));
    }

    private JsonObject httpRequest(String method, JsonObject data) {
        String event = switch (method) {
            case "player.info" -> "player_join";
            case "store.products" -> "get_products";
            case "store.chest" -> "get_chest";
            case "store.purchase" -> "purchase_product";
            case "store.chest_use" -> "use_chest_item";
            default -> throw new RequestFailedException(RequestFailedException.UNKNOWN_METHOD, method);
        };
        JsonObject body = data == null ? new JsonObject() : data.deepCopy();
        if (body.has("name")) {
            JsonElement name = body.remove("name");
            body.add("username", name);
        }
        if ("player.info".equals(method)) body.addProperty("refresh", true);
        JsonArray results;
        try {
            results = api.events(List.of(HttpApi.event(event, body)));
            httpReachable = true;
        } catch (HttpApi.TokenRevokedException revokedToken) {
            revokedByBackend();
            throw new RequestFailedException(RequestFailedException.NOT_CONNECTED, null);
        } catch (HttpApi.UnreachableException unreachable) {
            httpReachable = false;
            throw new RequestFailedException(RequestFailedException.NOT_CONNECTED, null);
        }
        JsonArray replies = results.size() > 0 && results.get(0).isJsonArray() ? results.get(0).getAsJsonArray() : new JsonArray();
        for (JsonElement reply : replies) {
            if (!reply.isJsonObject()) continue;
            JsonObject message = reply.getAsJsonObject();
            if ("error".equals(Json.str(message, "type"))) {
                throw new RequestFailedException(Json.str(message, "code"), Json.str(message, "message"));
            }
            JsonObject payload = Json.obj(message, "payload");
            if (payload == null) payload = Json.obj(message, "data");
            return payload == null ? new JsonObject() : payload;
        }
        throw new RequestFailedException(RequestFailedException.FAILED, null);
    }

    private CompletableFuture<JsonObject> requestPlayerInfo(String username, PlayerIdentity identity) {
        return call("player.info", playerRef(username, identity)).whenComplete((result, error) -> {
            if (error == null) store.playerInfo(result);
            else log.debug("[CrafterConnect] Player info unavailable (" + code(error) + ").");
        });
    }

    private CompletableFuture<JsonObject> chestRequest(String username, PlayerIdentity identity) {
        return call("store.chest", playerRef(username, identity)).whenComplete((result, error) -> {
            if (error == null) store.chest(result);
            else log.debug("[CrafterConnect] Chest unavailable (" + code(error) + ").");
        });
    }

    private void refreshPlayer(String username) {
        chestRequest(username, null);
        requestPlayerInfo(username, null);
    }

    @Override
    public void getProducts() {
        CrafterWebSocketClient p2 = protocol2;
        if (p2 != null) {
            p2.getProducts();
            return;
        }
        call("store.products", new JsonObject()).whenComplete((result, error) -> {
            if (error == null) store.products(result);
            else log.debug("[CrafterConnect] Products unavailable (" + code(error) + ").");
        });
    }

    @Override
    public void purchaseProduct(String username, PlayerIdentity identity, String productId) {
        CrafterWebSocketClient p2 = protocol2;
        if (p2 != null) {
            p2.purchaseProduct(username, identity, productId);
            return;
        }
        JsonObject data = playerRef(username, identity);
        data.addProperty("productId", productId);
        call("store.purchase", data).whenComplete((result, error) -> {
            if (error == null) store.purchase(result, this::refreshPlayer);
            else store.purchaseFailed(username, unreachableMessage(error));
        });
    }

    @Override
    public void getChest(String username, PlayerIdentity identity) {
        CrafterWebSocketClient p2 = protocol2;
        if (p2 != null) {
            p2.getChest(username, identity);
            return;
        }
        chestRequest(username, identity);
    }

    @Override
    public void useChestItem(String username, PlayerIdentity identity, String chestItemId) {
        CrafterWebSocketClient p2 = protocol2;
        if (p2 != null) {
            p2.useChestItem(username, identity, chestItemId);
            return;
        }
        JsonObject data = playerRef(username, identity);
        data.addProperty("chestItemId", chestItemId);
        call("store.chest_use", data).whenComplete((result, error) -> {
            if (error == null) store.useItem(result, this::refreshPlayer);
            else store.useItemFailed(username, unreachableMessage(error));
        });
    }

    private String unreachableMessage(Throwable error) {
        Throwable cause = unwrap(error);
        if (cause instanceof RequestFailedException failed && !RequestFailedException.NOT_CONNECTED.equals(failed.code())
                && !RequestFailedException.TIMEOUT.equals(failed.code()) && failed.getMessage() != null
                && !failed.getMessage().equals(failed.code())) {
            return failed.getMessage();
        }
        LanguageManager lang = language.get();
        return lang.has("store_unreachable") ? lang.getMessage("store_unreachable") : "Crafter could not be reached.";
    }

    private void refreshStatistics() {
        Welcome w = welcome;
        if (w == null || w.websiteId() == null || !isConnected()) return;
        JsonObject stats = api.statistics(w.websiteId());
        if (stats != null) store.statistics(stats);
    }

    // --- Playtime (#529) ---

    @Override
    public boolean sendPlayerStats(JsonObject data) {
        CrafterWebSocketClient p2 = protocol2;
        if (p2 != null) return p2.sendPlayerStats(data);
        List<String> keys = sampleKeys(data);
        WebSocketSession s = session;
        if (s != null && s.isWelcomed()) {
            if (!s.welcome().accepted("player_stats")) return false;
            if (!s.sendEvent("player.stats", data)) return false;
            // player.stats has no reply: the samples count as delivered once a later ping is answered
            s.roundTrip().thenRun(() -> {
                if (listener != null) listener.onPlayerStatsAck(keys);
            });
            return true;
        }
        if (httpActive && httpReachable) {
            submit(net, () -> postEvents(List.of(HttpApi.event("player_stats", data))));
            return true;
        }
        return false;
    }

    static List<String> sampleKeys(JsonObject data) {
        List<String> keys = new ArrayList<>();
        JsonArray samples = Json.arr(data, "samples");
        if (samples == null) return keys;
        for (JsonElement e : samples) {
            if (!e.isJsonObject()) continue;
            JsonObject s = e.getAsJsonObject();
            String uuid = Json.str(s, "uuid");
            String at = Json.str(s, "sampledAt");
            if (uuid != null && at != null) keys.add(uuid + ":" + at);
        }
        return keys;
    }

    // --- Acks ---

    private void scheduleAckFlush() {
        WebSocketSession s = session;
        if (s != null && s.isWelcomed()) {
            s.scheduleFlush(timings.ackBatchDelay.toMillis());
            return;
        }
        if (httpActive && httpFlushScheduled.compareAndSet(false, true)) {
            try {
                timer.schedule(() -> submit(net, () -> {
                    httpFlushScheduled.set(false);
                    try {
                        flushAcksOverHttp();
                    } catch (HttpApi.TokenRevokedException revokedToken) {
                        revokedByBackend();
                    } catch (HttpApi.UnreachableException unreachable) {
                        httpReachable = false;
                    }
                }), timings.ackBatchDelay.toMillis(), TimeUnit.MILLISECONDS);
            } catch (RuntimeException shuttingDown) {
                httpFlushScheduled.set(false);
            }
        }
    }

    private void flushAcksOverHttp() throws HttpApi.TokenRevokedException, HttpApi.UnreachableException {
        while (httpActive) {
            AckOutbox.Batch batch = outbox.take(Welcome.DEFAULT_MAX_BATCH, Welcome.DEFAULT_MAX_BATCH);
            if (batch.isEmpty()) return;
            boolean ok = false;
            try {
                ok = api.acks(batch);
                httpReachable = true;
            } finally {
                if (ok) outbox.confirm(batch);
                else outbox.release(batch);
            }
        }
    }

    // --- HTTP fallback (Driver) ---

    @Override
    public void httpStarting() {
        httpActive = true;
        httpReachable = false;
        httpHelloDone = false;
        lastHttpHeartbeat = 0;
        processor.setSender(batchedSender);
    }

    @Override
    public int httpCycle(int waitSeconds) throws HttpApi.TokenRevokedException, HttpApi.UnreachableException {
        if (!httpHelloDone) {
            List<JsonObject> events = new ArrayList<>();
            events.add(HttpApi.event("hello", httpHello()));
            if (config.isReportPlayers()) {
                for (OnlinePlayer p : platform.onlinePlayerList()) {
                    events.add(HttpApi.event("player_join", legacyBody(p.name(), identityOf(p))));
                }
            }
            for (int i = 0; i < events.size(); i += HttpApi.MAX_EVENTS) {
                dispatchReplies(api.events(events.subList(i, Math.min(events.size(), i + HttpApi.MAX_EVENTS))));
            }
            httpReachable = true;
            httpHelloDone = true;
            lastHttpHeartbeat = System.nanoTime();
            authenticated(lastAuthOrEmpty());
        }
        flushAcksOverHttp();
        if (System.nanoTime() - lastHttpHeartbeat >= timings.httpHeartbeat.toNanos()) {
            api.events(List.of(HttpApi.event("heartbeat", pingData())));
            lastHttpHeartbeat = System.nanoTime();
        }
        List<JsonObject> commands;
        try {
            commands = api.commands(waitSeconds, pollPlayers());
            httpReachable = true;
        } catch (HttpApi.UnreachableException unreachable) {
            httpReachable = false;
            throw unreachable;
        }
        for (JsonObject command : commands) submit(delivery, () -> handleCommand(command));
        return commands.size();
    }

    private CrafterWebSocketClient.AuthInfo lastAuthOrEmpty() {
        Welcome w = welcome;
        return w == null ? new CrafterWebSocketClient.AuthInfo(null, null, null, List.of())
                : new CrafterWebSocketClient.AuthInfo(w.websiteId(), w.serverId(), w.identityType(), w.allowedCommandPrefixes());
    }

    private JsonObject httpHello() {
        JsonObject data = helloData();
        data.remove("protocol");
        data.addProperty("protocol", BuildInfo.PROTOCOL_V3);
        data.addProperty("transport", "http");
        data.addProperty("version", BuildInfo.version());
        data.remove("onlineOnly");
        return data;
    }

    /** {@code players} for the long poll: online identities, or null (every command) without player reporting */
    List<String> pollPlayers() {
        if (!config.isReportPlayers()) return null;
        List<String> list = new ArrayList<>();
        for (OnlinePlayer p : platform.onlinePlayerList()) {
            String value = identityOf(p).getValue();
            if (value == null || value.isBlank() || value.indexOf(',') >= 0) continue;
            list.add(value);
            if (list.size() > HttpApi.MAX_POLL_PLAYERS) return null;
        }
        return list;
    }

    private void postEvents(List<JsonObject> events) {
        try {
            dispatchReplies(api.events(events));
            httpReachable = true;
        } catch (HttpApi.TokenRevokedException revokedToken) {
            revokedByBackend();
        } catch (HttpApi.UnreachableException unreachable) {
            httpReachable = false;
            log.debug("[CrafterConnect] Event not sent (" + unreachable.getMessage() + ").");
        }
    }

    /** Protocol 2 replies of {@code POST /plugin/v2/events} (player_info, player_stats_ack …) */
    private void dispatchReplies(JsonArray results) {
        for (JsonElement perEvent : results) {
            if (!perEvent.isJsonArray()) continue;
            for (JsonElement reply : perEvent.getAsJsonArray()) {
                if (!reply.isJsonObject()) continue;
                JsonObject message = reply.getAsJsonObject();
                if ("player_stats_ack".equals(Json.str(message, "type"))) {
                    List<String> keys = new ArrayList<>();
                    JsonArray list = Json.arr(Json.obj(message, "payload"), "keys");
                    if (list != null) for (JsonElement k : list) if (k.isJsonPrimitive()) keys.add(k.getAsString());
                    if (listener != null) listener.onPlayerStatsAck(keys);
                    continue;
                }
                store.dispatch(message, this::refreshPlayer);
            }
        }
    }

    @Override
    public void httpStopped() {
        httpActive = false;
        httpReachable = false;
    }

    // --- Protocol 2 (Driver) ---

    @Override
    public void startProtocol2() {
        CrafterWebSocketClient client = new CrafterWebSocketClient(config, platform, processor, statistics, players, market,
                language, serverInfo, new CrafterWebSocketClient.Listener() {
                    @Override public void onAuthenticated(CrafterWebSocketClient.AuthInfo info) {
                        authenticated(info);
                    }
                    @Override public void onTokenRejected(String reason) {
                        // reported once by revokedByBackend
                    }
                    @Override public void onDisconnected() {
                        if (listener != null) listener.onDisconnected();
                    }
                    @Override public void onPlayerStatsAck(List<String> keys) {
                        if (listener != null) listener.onPlayerStatsAck(keys);
                    }
                });
        protocol2 = client;
        client.start();
    }

    @Override
    public boolean protocol2Revoked() {
        CrafterWebSocketClient client = protocol2;
        return client != null && client.isStopped();
    }

    @Override
    public void stopProtocol2() {
        CrafterWebSocketClient client = protocol2;
        protocol2 = null;
        if (client == null) return;
        client.shutdown();
        if (!revoked) processor.setSender(batchedSender);
    }

    // --- Helpers ---

    private static void submit(ExecutorService executor, Runnable task) {
        if (executor == null) return;
        try {
            executor.execute(task);
        } catch (RejectedExecutionException shuttingDown) {
            // stopping
        }
    }

    private static void awaitQuietly(CompletableFuture<?> future) {
        try {
            future.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // logged by the request's own handler
        }
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && (current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException)) {
            current = current.getCause();
        }
        return current;
    }

    private static String code(Throwable error) {
        Throwable cause = unwrap(error);
        return cause instanceof RequestFailedException failed ? failed.code() : cause.getClass().getSimpleName();
    }

    private static String normalizeUuid(String uuid) {
        return uuid == null ? "" : uuid.replace("-", "").toLowerCase(Locale.ROOT);
    }
}
