package net.crafter.plugin.core.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.crafter.plugin.core.connect.HttpTransport;
import org.java_websocket.WebSocket;
import org.java_websocket.WebSocketImpl;
import org.java_websocket.drafts.Draft;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.framing.CloseFrame;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshakeBuilder;
import org.java_websocket.server.WebSocketServer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-process Crafter backend for protocol 3 (backend docs/architecture/game-connectors.md section 9) on a local port,
 * mirroring the Hytale core's FakeWsBackend: token check (4001), hello → welcome, resume acks applied before the replay
 * of unacked commands, pushes in creation order, online-only filtering from player events, ack batches answered with a
 * response, pong, requests in both directions. The same command queue backs the HTTP fallback ({@link #http()}) and
 * a protocol 2 endpoint ({@code ?protocol=2}), so a switch between transports reads one queue. Knobs inject refused
 * upgrades, close codes, silence, lost acks and a backend that only speaks protocol 2.
 */
final class FakeV3Backend extends WebSocketServer {

    /** A message the fake received, with the connection number (1-based). */
    record Received(int connection, Envelope message) {
    }

    /** One queued command. state: pending | sent | acked | nacked */
    static final class Cmd {
        final String id;
        final String command;
        final String player;
        volatile String state = "pending";
        volatile String result;
        final AtomicInteger acks = new AtomicInteger();

        Cmd(String id, String command, String player) {
            this.id = id;
            this.command = command;
            this.player = player;
        }

        JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("commandId", id);
            json.addProperty("command", command);
            if (player != null) {
                json.addProperty("player", player);
                JsonObject identity = new JsonObject();
                identity.addProperty("type", "minecraft_java");
                identity.addProperty("value", player);
                json.add("identity", identity);
            } else {
                json.add("player", null);
            }
            return json;
        }
    }

    /** One upgraded connection. */
    final class Conn {
        final int number;
        final WebSocket socket;
        final String authorization;
        final String resource;
        final String userAgent;
        final boolean protocol2;
        final Set<String> online = ConcurrentHashMap.newKeySet();
        volatile boolean welcomed;
        volatile boolean onlineOnly;
        volatile Set<String> capabilities = Set.of();

        Conn(int number, WebSocket socket, String authorization, String resource, String userAgent, boolean protocol2) {
            this.number = number;
            this.socket = socket;
            this.authorization = authorization;
            this.resource = resource;
            this.userAgent = userAgent;
            this.protocol2 = protocol2;
        }

        void send(String type, String re, String name, JsonObject data) {
            sendRaw(new Envelope(type, "s" + ids.incrementAndGet(), System.currentTimeMillis(), re, name, data).toJson());
        }

        void sendRaw(String text) {
            try {
                socket.send(text);
            } catch (RuntimeException closed) {
                // gone
            }
        }
    }

    private final CountDownLatch started = new CountDownLatch(1);
    private final AtomicLong ids = new AtomicLong();
    private final AtomicInteger connectionCount = new AtomicInteger();
    private final Map<WebSocket, Conn> bySocket = new ConcurrentHashMap<>();
    private final Object queueLock = new Object();
    final Map<String, Cmd> queue = new LinkedHashMap<>();
    final List<Conn> connections = new CopyOnWriteArrayList<>();
    final List<Received> received = new CopyOnWriteArrayList<>();
    /** Protocol 2 messages ({event, data}) received on {@code ?protocol=2} sockets */
    final List<JsonObject> v2Received = new CopyOnWriteArrayList<>();
    final Map<String, CompletableFuture<JsonObject>> pendingRequests = new ConcurrentHashMap<>();
    /** HTTP fallback calls: "METHOD /path" */
    final List<String> httpCalls = new CopyOnWriteArrayList<>();
    final List<JsonObject> httpEvents = new CopyOnWriteArrayList<>();
    final List<JsonObject> httpAcks = new CopyOnWriteArrayList<>();

    volatile String validToken;
    /** The next N upgrade requests are refused (proxy without WebSocket support). */
    final AtomicInteger rejectUpgrades = new AtomicInteger();
    /** Close codes sent instead of {@code welcome}, one per hello. */
    final Queue<Integer> closeOnHello = new ConcurrentLinkedQueue<>();
    /** A backend that predates protocol 3: every socket is treated as protocol 2 ({@code auth_success}). */
    volatile boolean onlyProtocol2;
    volatile boolean answerPings = true;
    /** The next {@code ack} drops the connection before it is applied (the ack is lost). */
    volatile boolean dropOnNextAck;
    volatile long heartbeatIntervalMs = 200;
    volatile long heartbeatTimeoutMs = 3000;
    volatile long requestTimeoutMs = 2000;
    private volatile Conn current;

    FakeV3Backend(String token) {
        super(new InetSocketAddress("127.0.0.1", 0));
        this.validToken = token;
        setReuseAddr(true);
        setConnectionLostTimeout(0);
    }

    static FakeV3Backend startNew(String token) throws InterruptedException {
        FakeV3Backend backend = new FakeV3Backend(token);
        backend.start();
        if (!backend.started.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("fake backend did not start");
        for (int i = 0; i < 100 && backend.getPort() == 0; i++) Thread.sleep(20);
        return backend;
    }

    /** api-url for the plugin config */
    String apiUrl() {
        return "127.0.0.1:" + getPort();
    }

    void shutdown() {
        try {
            stop(500);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // --- Queue ---

    void enqueue(String commandId, String command, String player) {
        synchronized (queueLock) {
            queue.put(commandId, new Cmd(commandId, command, player));
        }
    }

    /** Queues a command and pushes it to the current session (like an order being paid). */
    void enqueueAndPush(String commandId, String command, String player) {
        enqueue(commandId, command, player);
        Conn conn = current;
        if (conn != null) push(conn, false);
    }

    /** Pushes a command again with the same id (redelivery while the first one may still run). */
    void pushAgain(String commandId) {
        Conn conn = current;
        Cmd cmd;
        synchronized (queueLock) {
            cmd = queue.get(commandId);
        }
        if (conn != null && cmd != null) conn.send("command", null, null, cmd.toJson());
    }

    Cmd cmd(String commandId) {
        synchronized (queueLock) {
            return queue.get(commandId);
        }
    }

    /** Commands to push: unacked ones sent earlier (on a new session) and pending ones, oldest first. */
    private List<JsonObject> claim(Set<String> online, boolean replay) {
        List<JsonObject> out = new ArrayList<>();
        synchronized (queueLock) {
            for (Cmd cmd : queue.values()) {
                boolean due = "pending".equals(cmd.state) || (replay && "sent".equals(cmd.state));
                if (!due) continue;
                if (online != null && cmd.player != null && !online.contains(cmd.player.toLowerCase(Locale.ROOT))) continue;
                cmd.state = "sent";
                out.add(cmd.toJson());
            }
        }
        return out;
    }

    int applyAcks(JsonObject body) {
        synchronized (queueLock) {
            return applyAcksLocked(body);
        }
    }

    private int applyAcksLocked(JsonObject body) {
        int accepted = 0;
        JsonArray acks = Json.arr(body, "acks");
        if (acks != null) {
            for (JsonElement e : acks) {
                String id = Json.str(e.getAsJsonObject(), "commandId");
                Cmd cmd = id == null ? null : queue.get(id);
                if (cmd != null) {
                    String status = Json.str(e.getAsJsonObject(), "status");
                    if (!"queued".equals(status)) cmd.state = "acked";
                    cmd.result = status;
                    cmd.acks.incrementAndGet();
                }
                if (id != null) accepted++;
            }
        }
        JsonArray nacks = Json.arr(body, "nacks");
        if (nacks != null) {
            for (JsonElement e : nacks) {
                String id = Json.str(e.getAsJsonObject(), "commandId");
                Cmd cmd = id == null ? null : queue.get(id);
                if (cmd != null) {
                    cmd.state = "nacked";
                    cmd.result = Json.str(e.getAsJsonObject(), "reason");
                }
                if (id != null) accepted++;
            }
        }
        return accepted;
    }

    // --- Queries ---

    int attempts() {
        return connectionCount.get();
    }

    Conn current() {
        return current;
    }

    List<Envelope> messages(String type) {
        List<Envelope> list = new ArrayList<>();
        for (Received item : received) if (item.message().type().equals(type)) list.add(item.message());
        return list;
    }

    List<Envelope> events(String name) {
        List<Envelope> list = new ArrayList<>();
        for (Envelope message : messages("event")) if (name.equals(message.name())) list.add(message);
        return list;
    }

    List<Envelope> requests(String name) {
        List<Envelope> list = new ArrayList<>();
        for (Envelope message : messages("request")) if (name.equals(message.name())) list.add(message);
        return list;
    }

    List<Envelope> hellos() {
        return messages("hello");
    }

    int welcomedConnections() {
        int count = 0;
        for (Conn conn : connections) if (conn.welcomed) count++;
        return count;
    }

    /** Backend → plugin request on the current session; completes with the response {@code data}. */
    CompletableFuture<JsonObject> request(String method, JsonObject data) {
        CompletableFuture<JsonObject> result = new CompletableFuture<>();
        Conn conn = current;
        if (conn == null) {
            result.completeExceptionally(new IllegalStateException("no session"));
            return result;
        }
        String id = "s" + ids.incrementAndGet();
        pendingRequests.put(id, result);
        conn.sendRaw(new Envelope("request", id, System.currentTimeMillis(), null, method, data).toJson());
        return result;
    }

    /** Backend ping on the current session; returns its id. */
    String ping() {
        Conn conn = current;
        String id = "s" + ids.incrementAndGet();
        if (conn != null) conn.sendRaw(new Envelope("ping", id, System.currentTimeMillis(), null, null, new JsonObject()).toJson());
        return id;
    }

    // --- WebSocket server ---

    @Override
    public ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(WebSocket conn, Draft draft, ClientHandshake request)
            throws InvalidDataException {
        if (rejectUpgrades.get() > 0 && rejectUpgrades.getAndDecrement() > 0) {
            connectionCount.incrementAndGet();
            throw new InvalidDataException(CloseFrame.POLICY_VALIDATION, "upgrade refused");
        }
        return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request);
    }

    @Override
    public void onOpen(WebSocket socket, ClientHandshake hs) {
        int number = connectionCount.incrementAndGet();
        String resource = hs.getResourceDescriptor();
        boolean protocol2 = onlyProtocol2 || !resource.contains("protocol=3");
        Conn conn = new Conn(number, socket, hs.getFieldValue("Authorization"), resource, hs.getFieldValue("User-Agent"), protocol2);
        bySocket.put(socket, conn);
        connections.add(conn);
        boolean tokenOk = validToken != null && ("Bearer " + validToken).equals(conn.authorization);
        if (protocol2) {
            if (!tokenOk) {
                conn.sendRaw("{\"type\":\"error\",\"code\":\"server_token_invalid\",\"message\":\"Server token is invalid\"}");
                socket.close(4001, "Server token is invalid");
                return;
            }
            current = conn;
            conn.sendRaw("{\"type\":\"auth_success\",\"message\":\"Connected successfully\",\"payload\":{\"websiteId\":\"web_1\","
                    + "\"serverId\":\"srv_1\",\"protocol\":2,\"game\":\"minecraft\",\"identityType\":\"minecraft_java\","
                    + "\"settings\":{\"allowedCommandPrefixes\":[]}}}");
            return;
        }
        if (!tokenOk) {
            JsonObject error = new JsonObject();
            error.addProperty("code", "server_token_invalid");
            error.addProperty("message", "Server token is invalid");
            conn.send("error", null, null, error);
            socket.close(4001, "server_token_invalid");
        }
    }

    @Override
    public void onClose(WebSocket socket, int code, String reason, boolean remote) {
        Conn conn = bySocket.remove(socket);
        if (conn != null && current == conn) current = null;
    }

    @Override
    public void onMessage(WebSocket socket, String text) {
        Conn conn = bySocket.get(socket);
        if (conn == null) return;
        if (conn.protocol2) {
            JsonObject json = Envelope.object(text);
            if (json != null) v2Received.add(json);
            return;
        }
        Envelope message;
        try {
            message = Envelope.parse(text);
        } catch (IllegalArgumentException invalid) {
            return;
        }
        received.add(new Received(conn.number, message));
        switch (message.type()) {
            case "hello" -> hello(conn, message);
            case "ping" -> {
                if (answerPings) conn.send("pong", message.id(), null, new JsonObject());
            }
            case "ack" -> {
                if (dropOnNextAck) {
                    dropOnNextAck = false;
                    received.remove(received.size() - 1); // never arrived as far as the backend knows
                    ((WebSocketImpl) socket).closeConnection(CloseFrame.ABNORMAL_CLOSE, "dropped");
                    return;
                }
                int accepted = applyAcks(message.data());
                JsonObject body = new JsonObject();
                body.addProperty("ok", true);
                JsonObject result = new JsonObject();
                result.addProperty("accepted", accepted);
                body.add("result", result);
                conn.send("response", message.id(), null, body);
            }
            case "event" -> playerEvent(conn, message);
            case "response" -> {
                CompletableFuture<JsonObject> pending = message.re() == null ? null : pendingRequests.remove(message.re());
                if (pending != null) pending.complete(message.data());
            }
            case "request" -> conn.send("response", message.id(), null, answer(message));
            default -> {
                // pong and anything else
            }
        }
    }

    @Override
    public void onError(WebSocket socket, Exception ex) {
        // connection errors are part of the tests
    }

    @Override
    public void onStart() {
        started.countDown();
    }

    private void hello(Conn conn, Envelope message) {
        JsonObject data = message.data();
        JsonObject resume = Json.obj(data, "resume");
        if (resume != null) applyAcks(resume);
        Integer closeCode = closeOnHello.poll();
        if (closeCode != null) {
            conn.socket.close(closeCode, "test");
            return;
        }
        conn.onlineOnly = Boolean.TRUE.equals(Json.bool(data, "onlineOnly"));
        Set<String> known = Set.of("players", "player_online", "server_status", "console", "player_stats", "connectors", "store");
        Set<String> accepted = new HashSet<>();
        JsonArray capabilities = new JsonArray();
        JsonArray requested = Json.arr(data, "capabilities");
        if (requested != null) {
            for (JsonElement e : requested) {
                String c = e.getAsString();
                if (known.contains(c) && accepted.add(c)) capabilities.add(c);
            }
        }
        conn.capabilities = accepted;
        JsonObject heartbeat = new JsonObject();
        heartbeat.addProperty("intervalMs", heartbeatIntervalMs);
        heartbeat.addProperty("timeoutMs", heartbeatTimeoutMs);
        JsonObject limits = new JsonObject();
        limits.addProperty("maxMessageBytes", 65_536);
        limits.addProperty("maxBatch", 100);
        limits.addProperty("maxInflightCommands", 100);
        limits.addProperty("ratePerSecond", 20);
        limits.addProperty("burst", 60);
        limits.addProperty("requestTimeoutMs", requestTimeoutMs);
        JsonObject settings = new JsonObject();
        settings.add("allowedCommandPrefixes", new JsonArray());
        JsonObject welcome = new JsonObject();
        welcome.addProperty("protocol", 3);
        welcome.addProperty("sessionId", "ws_" + conn.number);
        welcome.addProperty("websiteId", "web_1");
        welcome.addProperty("serverId", "srv_1");
        welcome.addProperty("game", "minecraft");
        welcome.addProperty("identityType", "minecraft_java");
        welcome.add("capabilities", capabilities);
        welcome.add("heartbeat", heartbeat);
        welcome.add("limits", limits);
        welcome.add("settings", settings);
        conn.send("welcome", message.id(), null, welcome);
        conn.welcomed = true;
        current = conn;
        push(conn, true);
    }

    private void playerEvent(Conn conn, Envelope message) {
        JsonObject data = message.data();
        String name = message.name() == null ? "" : message.name();
        switch (name) {
            case "player.join" -> {
                String value = Json.str(Json.obj(data, "identity"), "value");
                if (value != null) conn.online.add(value.toLowerCase(Locale.ROOT));
            }
            case "player.quit" -> {
                String value = Json.str(Json.obj(data, "identity"), "value");
                if (value != null) conn.online.remove(value.toLowerCase(Locale.ROOT));
            }
            case "players.snapshot" -> {
                conn.online.clear();
                JsonArray players = Json.arr(data, "players");
                if (players != null) {
                    for (JsonElement e : players) {
                        String value = Json.str(Json.obj(e.getAsJsonObject(), "identity"), "value");
                        if (value != null) conn.online.add(value.toLowerCase(Locale.ROOT));
                    }
                }
            }
            default -> {
                return;
            }
        }
        push(conn, false);
    }

    /** Resume (replay unacked, then pending) or push pending; online-only sessions get only online players' commands. */
    private void push(Conn conn, boolean replay) {
        if (!conn.welcomed) return;
        Set<String> filter = conn.onlineOnly ? Set.copyOf(conn.online) : null;
        for (JsonObject command : claim(filter, replay)) conn.send("command", null, null, command);
    }

    /** Plugin → backend requests (protocol 2 reply payloads) */
    private JsonObject answer(Envelope message) {
        JsonObject data = message.data();
        String player = Json.str(data, "name");
        JsonObject result = new JsonObject();
        switch (message.name() == null ? "" : message.name()) {
            case "player.info" -> {
                result.addProperty("username", player);
                result.addProperty("id", "u_" + player);
                result.addProperty("balance", 12.5);
                JsonObject role = new JsonObject();
                role.addProperty("id", "r1");
                role.addProperty("name", "VIP");
                result.add("role", role);
            }
            case "store.products" -> {
                JsonArray products = new JsonArray();
                JsonObject product = new JsonObject();
                product.addProperty("id", "p1");
                product.addProperty("name", "VIP");
                products.add(product);
                result.add("products", products);
                result.add("categories", new JsonArray());
            }
            case "store.chest" -> {
                result.addProperty("username", player);
                result.add("items", new JsonArray());
            }
            case "store.purchase", "store.chest_use" -> {
                result.addProperty("username", player);
                result.addProperty("success", true);
                result.addProperty("message", "ok");
            }
            default -> {
                JsonObject body = new JsonObject();
                body.addProperty("ok", false);
                JsonObject error = new JsonObject();
                error.addProperty("code", "unknown_method");
                body.add("error", error);
                return body;
            }
        }
        JsonObject body = new JsonObject();
        body.addProperty("ok", true);
        body.add("result", result);
        return body;
    }

    // --- HTTP fallback (sections 4.3-4.5) on the same queue ---

    HttpTransport http() {
        return new HttpTransport() {
            @Override
            public Response send(String method, URI uri, Map<String, String> headers, String body) {
                return send(method, uri, headers, body, null);
            }

            @Override
            public Response send(String method, URI uri, Map<String, String> headers, String body, Duration timeout) {
                String path = uri.getPath();
                httpCalls.add(method + " " + path);
                if (path.contains("/statistics")) {
                    return new Response(200, "{\"latest\":{\"purchases\":[],\"payments\":[],\"signups\":[]},\"topCreditLoaders\":[],\"totalUsers\":7}");
                }
                if (validToken == null || !("Bearer " + validToken).equals(headers.get("Authorization"))) {
                    return new Response(401, "{\"type\":\"server_token_invalid\"}");
                }
                JsonObject json = body == null ? null : Envelope.object(body);
                switch (path) {
                    case "/plugin/v2/events" -> {
                        JsonArray results = new JsonArray();
                        JsonArray events = Json.arr(json, "events");
                        if (events != null) {
                            for (JsonElement e : events) {
                                httpEvents.add(e.getAsJsonObject());
                                results.add(httpEventReplies(e.getAsJsonObject()));
                            }
                        }
                        JsonObject out = new JsonObject();
                        out.add("results", results);
                        return new Response(200, out.toString());
                    }
                    case "/plugin/v2/acks" -> {
                        httpAcks.add(json);
                        JsonObject out = new JsonObject();
                        out.addProperty("accepted", applyAcks(json));
                        return new Response(200, out.toString());
                    }
                    case "/plugin/v2/commands" -> {
                        Set<String> online = null;
                        String query = uri.getRawQuery() == null ? "" : uri.getRawQuery();
                        for (String part : query.split("&")) {
                            if (part.startsWith("players=")) {
                                online = new HashSet<>();
                                String list = URLDecoder.decode(part.substring(8), StandardCharsets.UTF_8);
                                for (String p : list.split(",")) if (!p.isBlank()) online.add(p.toLowerCase(Locale.ROOT));
                            }
                        }
                        JsonArray commands = new JsonArray();
                        claim(online, false).forEach(commands::add);
                        JsonObject out = new JsonObject();
                        out.add("commands", commands);
                        out.addProperty("nextPollMs", 0);
                        return new Response(200, out.toString());
                    }
                    default -> {
                        return new Response(404, "{}");
                    }
                }
            }
        };
    }

    private JsonArray httpEventReplies(JsonObject event) {
        JsonArray replies = new JsonArray();
        String name = Json.str(event, "event");
        JsonObject data = Json.obj(event, "data");
        if ("player_stats".equals(name)) {
            JsonArray keys = new JsonArray();
            JsonArray samples = Json.arr(data, "samples");
            if (samples != null) {
                for (JsonElement s : samples) {
                    keys.add(Json.str(s.getAsJsonObject(), "uuid") + ":" + Json.str(s.getAsJsonObject(), "sampledAt"));
                }
            }
            JsonObject payload = new JsonObject();
            payload.add("keys", keys);
            JsonObject reply = new JsonObject();
            reply.addProperty("type", "player_stats_ack");
            reply.add("payload", payload);
            replies.add(reply);
        } else if ("get_products".equals(name)) {
            JsonObject payload = new JsonObject();
            payload.add("products", new JsonArray());
            payload.add("categories", new JsonArray());
            JsonObject reply = new JsonObject();
            reply.addProperty("type", "products_list");
            reply.add("payload", payload);
            replies.add(reply);
        }
        return replies;
    }
}
