package net.crafter.plugin.core.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.crafter.plugin.core.LanguageManager;
import net.crafter.plugin.core.MarketManager;
import net.crafter.plugin.core.PlayerManager;
import net.crafter.plugin.core.StatisticsManager;
import net.crafter.plugin.core.config.CrafterConfig;
import net.crafter.plugin.core.connect.ServerInfo;
import net.crafter.plugin.core.delivery.CommandGuard;
import net.crafter.plugin.core.delivery.CommandProcessor;
import net.crafter.plugin.core.delivery.CommandStore;
import net.crafter.plugin.core.model.PlayerIdentity;
import net.crafter.plugin.core.support.Fakes;
import net.crafter.plugin.core.websocket.CrafterWebSocketClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Protocol 3 conformance against a fake backend on 127.0.0.1 (no real Crafter): handshake, push + batched ack,
 * resume, duplicate command, revocation (4001), HTTP fallback and return, protocol 2 fallback, requests, heartbeat,
 * player events and online-only push. Mirrors the Hytale core tests in crafter-connectors.
 */
class ConnectorClientTest {

    static final String TOKEN = "cct_" + "Tk3_".repeat(11);

    private FakeV3Backend backend;
    private ConnectorClient client;
    private Fakes.FakePlatform platform;
    private CommandStore store;
    private CrafterConfig config;
    private final List<CrafterWebSocketClient.AuthInfo> auths = Collections.synchronizedList(new ArrayList<>());
    private final List<List<String>> statsAcks = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger rejected = new AtomicInteger();
    private volatile CrafterWebSocketClient.AuthInfo auth;

    @AfterEach
    void tearDown() {
        if (client != null) client.shutdown();
        if (backend != null) backend.shutdown();
    }

    private static Timings fast() {
        Timings t = Timings.defaults();
        t.connectTimeout = Duration.ofSeconds(3);
        t.welcomeTimeout = Duration.ofSeconds(3);
        t.backoffBase = Duration.ofMillis(20);
        t.backoffMax = Duration.ofMillis(200);
        t.conflictDelay = Duration.ofMillis(50);
        t.replacedDelay = Duration.ofMillis(50);
        t.rateLimitedDelay = Duration.ofMillis(50);
        t.tooManySessionsDelay = Duration.ofMillis(50);
        t.storeUnavailableDelay = Duration.ofMillis(50);
        t.probeInterval = Duration.ofMillis(400);
        t.legacyRetry = Duration.ofMinutes(5);
        t.ackBatchDelay = Duration.ofMillis(300);
        t.longPollWaitSeconds = 0;
        t.idlePollDelay = Duration.ofMillis(50);
        t.httpHeartbeat = Duration.ofMillis(100);
        t.httpErrorBase = Duration.ofMillis(50);
        t.jitter = () -> 1.0;
        return t;
    }

    private ConnectorClient start(Timings timings) {
        return start(timings, c -> { });
    }

    private ConnectorClient start(Timings timings, java.util.function.Consumer<CrafterConfig> configure) {
        if (platform == null) platform = new Fakes.FakePlatform();
        store = new CommandStore(null);
        config = new CrafterConfig();
        config.setApiUrl(backend.apiUrl());
        config.setUseSsl(false);
        config.setServerToken(TOKEN);
        configure.accept(config);
        CommandProcessor processor = new CommandProcessor(store, platform,
                () -> new CommandGuard(null, "minecraft_java", List.of(), auth == null ? List.of() : auth.allowedCommandPrefixes()),
                platform.log);
        client = new ConnectorClient(config, platform, processor, new StatisticsManager(), new PlayerManager(),
                new MarketManager(), () -> {
                    LanguageManager lang = new LanguageManager("en");
                    lang.setMessages(Fakes.messages());
                    return lang;
                },
                () -> new ServerInfo("paper", "2.1.0", "1.21.4", 100, null, 0, "."),
                (name, uuid) -> new PlayerIdentity(PlayerIdentity.MINECRAFT_JAVA, name), backend.http(),
                new CrafterWebSocketClient.Listener() {
                    @Override public void onAuthenticated(CrafterWebSocketClient.AuthInfo info) {
                        auth = info;
                        auths.add(info);
                    }
                    @Override public void onTokenRejected(String reason) { rejected.incrementAndGet(); }
                    @Override public void onPlayerStatsAck(List<String> keys) { statsAcks.add(keys); }
                }, timings);
        client.start();
        return client;
    }

    private static void waitFor(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(20);
        }
        fail("timed out waiting for " + what);
    }

    private long executedCount(String command) {
        synchronized (platform.executed) {
            return platform.executed.stream().filter(command::equals).count();
        }
    }

    private int ackedEntries() {
        int count = 0;
        for (Envelope ack : backend.messages("ack")) count += ack.data().getAsJsonArray("acks").size();
        return count;
    }

    // --- Handshake ---

    @Test
    void handshakeUsesHeaderTokenAndDeclaresMinecraftCapabilities() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        platform = new Fakes.FakePlatform();
        platform.playerStats = true;
        start(fast());
        waitFor("welcome", () -> client.isConnected());

        FakeV3Backend.Conn conn = backend.connections.get(0);
        assertEquals("/website/plugin/wss?protocol=3", conn.resource, "token never in the URL");
        assertEquals("Bearer " + TOKEN, conn.authorization);
        assertTrue(conn.userAgent.startsWith("CrafterConnect/"));

        Envelope first = backend.received.get(0).message();
        assertEquals("hello", first.type(), "hello is the first message");
        JsonObject hello = first.data();
        assertEquals(3, hello.getAsJsonObject("protocol").get("min").getAsInt());
        assertEquals(3, hello.getAsJsonObject("protocol").get("max").getAsInt());
        assertEquals("minecraft", hello.get("game").getAsString());
        assertEquals("paper", hello.get("platform").getAsString());
        assertEquals("2.1.0", hello.get("pluginVersion").getAsString());
        assertEquals("1.21.4", hello.get("gameVersion").getAsString());
        assertEquals(100, hello.get("maxPlayers").getAsInt());
        assertTrue(hello.get("onlineOnly").getAsBoolean());
        List<String> capabilities = new ArrayList<>();
        hello.getAsJsonArray("capabilities").forEach(e -> capabilities.add(e.getAsString()));
        assertEquals(List.of("players", "player_online", "server_status", "store", "player_stats"), capabilities,
                "console is off by default");
        assertTrue(hello.getAsJsonObject("resume").getAsJsonArray("acks").isEmpty());

        assertEquals("websocket-v3", client.transport());
        waitFor("auth", () -> auth != null);
        assertEquals("srv_1", auth.serverId());
        assertEquals("minecraft_java", auth.identityType());
        waitFor("snapshot", () -> !backend.events("players.snapshot").isEmpty());
        assertFalse(platform.log.all().contains(TOKEN), "token never logged");
        assertTrue(platform.log.all().contains(TOKEN.substring(0, 8)), "only the prefix");
    }

    @Test
    void reportPlayersOffDropsPlayersAndOnlineOnly() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        start(fast(), c -> c.setReportPlayers(false));
        waitFor("welcome", () -> client.isConnected());
        JsonObject hello = backend.hellos().get(0).data();
        assertFalse(hello.get("onlineOnly").getAsBoolean());
        assertFalse(hello.getAsJsonArray("capabilities").toString().contains("\"players\""));
    }

    // --- Commands and acks ---

    @Test
    void pushedCommandsRunOnceAndAckInOneBatch() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        backend.heartbeatIntervalMs = 10_000; // no heartbeat-triggered flush inside the batch window
        start(fast());
        waitFor("welcome", () -> client.isConnected());
        Thread.sleep(100);

        backend.enqueueAndPush("cmd_1", "say one", null);
        backend.enqueueAndPush("cmd_2", "say two", null);
        backend.enqueueAndPush("cmd_3", "say three", null);
        waitFor("acks", () -> "acked".equals(backend.cmd("cmd_3").state) && "acked".equals(backend.cmd("cmd_1").state));

        assertEquals(List.of("say one", "say two", "say three"), new ArrayList<>(platform.executed), "creation order");
        assertEquals(1, backend.messages("ack").size(), "acks ready within the window go in one message");
        assertEquals(3, ackedEntries());
        waitFor("outbox empty", () -> store.outgoingCount() == 0);
        // response.ok removed them from the outbox
        assertEquals(0, store.outgoingCount());
    }

    @Test
    void duplicateCommandIsReAckedWithoutRunning() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        start(fast());
        waitFor("welcome", () -> client.isConnected());

        backend.enqueueAndPush("cmd_dup", "give Notch diamond", null);
        backend.pushAgain("cmd_dup");
        waitFor("first ack", () -> backend.cmd("cmd_dup").acks.get() >= 1);
        backend.pushAgain("cmd_dup");
        waitFor("re-ack", () -> backend.cmd("cmd_dup").acks.get() >= 2);
        assertEquals(1, executedCount("give Notch diamond"), "journal + in-flight set: runs at most once");
    }

    @Test
    void rejectedCommandIsNackedAndBridgeActionsUnsupported() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        start(fast());
        waitFor("welcome", () -> client.isConnected());

        backend.enqueueAndPush("cmd_bad", "say a\nop Notch", null);
        waitFor("nack", () -> "nacked".equals(backend.cmd("cmd_bad").state));
        assertEquals(CommandGuard.REASON_CONTROL_CHARACTER, backend.cmd("cmd_bad").result);

        JsonObject bridge = JsonParser.parseString("{\"commandId\":\"cmd_bridge\",\"command\":\"x\",\"connector\":{\"id\":\"discord\"}}").getAsJsonObject();
        backend.enqueue("cmd_bridge", "x", null);
        client.handleCommand(bridge);
        waitFor("bridge nack", () -> "nacked".equals(backend.cmd("cmd_bridge").state));
        assertEquals(CommandProcessor.REASON_CONNECTOR_UNSUPPORTED, backend.cmd("cmd_bridge").result);
        assertTrue(platform.executed.isEmpty());
    }

    @Test
    void lostAckGoesInHelloResumeAndCommandNeverRunsTwice() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        start(fast());
        waitFor("welcome", () -> client.isConnected());

        backend.dropOnNextAck = true;
        backend.enqueueAndPush("cmd_A", "say resume", null);
        waitFor("second session", () -> backend.welcomedConnections() >= 2);
        waitFor("acked by resume", () -> "acked".equals(backend.cmd("cmd_A").state));

        Envelope secondHello = backend.hellos().get(1);
        JsonArray resumed = secondHello.data().getAsJsonObject("resume").getAsJsonArray("acks");
        assertEquals("cmd_A", resumed.get(0).getAsJsonObject().get("commandId").getAsString());
        assertEquals(1, executedCount("say resume"));
        waitFor("outbox empty", () -> store.outgoingCount() == 0);
    }

    @Test
    void unackedCommandIsReplayedOnNewSessionAndRunsOnce() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        // Executed before a crash: the journal knows it, the backend still thinks it is "sent"
        platform = new Fakes.FakePlatform();
        start(fast());
        waitFor("welcome", () -> client.isConnected());
        backend.enqueueAndPush("cmd_R", "say replay", null);
        waitFor("acked", () -> "acked".equals(backend.cmd("cmd_R").state));
        backend.cmd("cmd_R").state = "sent";

        // Backend restart: replay after the next welcome
        backend.current().socket.close(1001, "restart");
        waitFor("second session", () -> backend.welcomedConnections() >= 2);
        waitFor("re-acked", () -> backend.cmd("cmd_R").acks.get() >= 2);
        assertEquals(1, executedCount("say replay"));
    }

    // --- Close codes ---

    @Test
    void revocationStopsEverything() throws Exception {
        backend = FakeV3Backend.startNew("cct_" + "Other".repeat(8));
        start(fast());
        waitFor("rejected", () -> rejected.get() == 1);
        Thread.sleep(300);
        assertEquals(1, backend.attempts(), "no reconnect after 4001");
        assertTrue(client.isStopped());
        assertEquals("server_token_invalid", client.lastError());
        assertEquals("stopped", client.transport());
        assertTrue(backend.httpCalls.isEmpty(), "no HTTP either");
    }

    @Test
    void replacedSessionReconnectsAfterMinimumAndWarns() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        backend.closeOnHello.add(ReconnectPolicy.REPLACED);
        start(fast());
        waitFor("welcome", () -> client.isConnected());
        assertEquals(2, backend.hellos().size());
        assertTrue(platform.log.all().contains("4009"));
    }

    @Test
    void protocolUnsupportedSwitchesToProtocol2() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        backend.closeOnHello.add(ReconnectPolicy.PROTOCOL_UNSUPPORTED);
        start(fast());
        waitFor("protocol 2 session", () -> client.isConnected() && "websocket-v2".equals(client.transport()));
        FakeV3Backend.Conn conn = backend.connections.get(backend.connections.size() - 1);
        assertEquals("/website/plugin/wss?protocol=2", conn.resource);
        assertEquals("Bearer " + TOKEN, conn.authorization);
        waitFor("v2 hello", () -> backend.v2Received.stream().anyMatch(m -> "hello".equals(Json.str(m, "event"))));
    }

    @Test
    void backendWithoutProtocol3IsDetectedFromAuthSuccess() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        backend.onlyProtocol2 = true;
        start(fast());
        waitFor("protocol 2 session", () -> client.isConnected() && "websocket-v2".equals(client.transport()));
        assertTrue(backend.connections.get(0).resource.contains("protocol=3"), "protocol 3 is tried first");

        // Store calls go through the protocol 2 client
        client.getProducts();
        waitFor("get_products", () -> backend.v2Received.stream().anyMatch(m -> "get_products".equals(Json.str(m, "event"))));
    }

    @Test
    void deadSocketIsDetectedAndReconnected() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        backend.heartbeatIntervalMs = 100;
        backend.heartbeatTimeoutMs = 600;
        backend.answerPings = false;
        start(fast());
        waitFor("reconnect after silence", () -> backend.welcomedConnections() >= 2);
        assertTrue(platform.log.all().contains("Nothing received from Crafter"));
    }

    // --- HTTP fallback ---

    @Test
    void fallsBackToHttpAfterThreeFailedHandshakesAndReturns() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        backend.rejectUpgrades.set(3);
        backend.enqueue("cmd_H", "say over http", null);
        Timings timings = fast();
        timings.probeInterval = Duration.ofMillis(1500);
        start(timings);

        waitFor("http mode", () -> "http".equals(client.transport()));
        waitFor("http ack", () -> "acked".equals(backend.cmd("cmd_H").state));
        assertEquals(1, executedCount("say over http"));
        assertTrue(backend.httpCalls.contains("GET /plugin/v2/commands"));
        assertTrue(backend.httpCalls.contains("POST /plugin/v2/acks"));
        assertTrue(backend.httpEvents.stream().anyMatch(e -> "hello".equals(Json.str(e, "event"))));
        assertTrue(client.isConnected());

        // The probe reaches welcome: back to the WebSocket
        waitFor("websocket again", () -> "websocket-v3".equals(client.transport()));
        backend.enqueueAndPush("cmd_W", "say over ws", null);
        waitFor("ws ack", () -> "acked".equals(backend.cmd("cmd_W").state));
        assertEquals(1, executedCount("say over http"));
        assertEquals(1, executedCount("say over ws"));
    }

    @Test
    void httpModeSendsOnlinePlayersAndHeartbeat() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        backend.rejectUpgrades.set(1000);
        platform = new Fakes.FakePlatform();
        platform.online.add("Alice");
        backend.enqueue("cmd_bob", "give Bob x", "Bob");
        backend.enqueue("cmd_alice", "give Alice x", "Alice");
        start(fast());

        waitFor("alice delivered", () -> "acked".equals(backend.cmd("cmd_alice").state));
        waitFor("heartbeat", () -> backend.httpEvents.stream().anyMatch(e -> "heartbeat".equals(Json.str(e, "event"))));
        assertTrue(backend.httpEvents.stream().anyMatch(e -> "player_join".equals(Json.str(e, "event"))));
        assertEquals("pending", backend.cmd("cmd_bob").state, "online-only: Bob is offline");
    }

    @Test
    void httpUnauthorizedRevokes() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        backend.rejectUpgrades.set(1000);
        start(fast());
        waitFor("http mode", () -> !backend.httpCalls.isEmpty());
        backend.validToken = null;
        waitFor("revoked", () -> client.isStopped());
        assertEquals(1, rejected.get());
    }

    // --- Requests, events, heartbeat ---

    @Test
    void answersBackendRequests() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        platform = new Fakes.FakePlatform();
        platform.online.add("Notch");
        start(fast());
        waitFor("welcome", () -> client.isConnected());

        JsonObject who = JsonParser.parseString("{\"identity\":{\"type\":\"minecraft_java\",\"value\":\"notch\"}}").getAsJsonObject();
        JsonObject online = backend.request("player.online", who).get(5, TimeUnit.SECONDS);
        assertTrue(online.get("ok").getAsBoolean());
        assertTrue(online.getAsJsonObject("result").get("online").getAsBoolean());
        assertEquals("Notch", online.getAsJsonObject("result").get("name").getAsString());

        JsonObject nobody = JsonParser.parseString("{\"identity\":{\"type\":\"minecraft_java\",\"value\":\"Herobrine\"}}").getAsJsonObject();
        assertFalse(backend.request("player.online", nobody).get(5, TimeUnit.SECONDS).getAsJsonObject("result").get("online").getAsBoolean());

        JsonObject list = backend.request("players.list", new JsonObject()).get(5, TimeUnit.SECONDS).getAsJsonObject("result");
        assertEquals(1, list.getAsJsonArray("players").size());
        assertEquals("Notch", list.getAsJsonArray("players").get(0).getAsJsonObject().get("name").getAsString());
        assertEquals(100, list.get("maxPlayers").getAsInt());

        JsonObject status = backend.request("server.status", new JsonObject()).get(5, TimeUnit.SECONDS).getAsJsonObject("result");
        assertEquals(1, status.get("online").getAsInt());
        assertEquals(100, status.get("maxPlayers").getAsInt());
        assertEquals("1.21.4", status.get("gameVersion").getAsString());
        assertTrue(status.has("uptimeSeconds"));

        JsonObject unknown = backend.request("world.save", new JsonObject()).get(5, TimeUnit.SECONDS);
        assertFalse(unknown.get("ok").getAsBoolean());
        assertEquals("unknown_method", unknown.getAsJsonObject("error").get("code").getAsString());

        JsonObject console = backend.request("console.exec", JsonParser.parseString("{\"command\":\"list\"}").getAsJsonObject())
                .get(5, TimeUnit.SECONDS);
        assertFalse(console.get("ok").getAsBoolean(), "console is off by default");
        assertEquals("capability_missing", console.getAsJsonObject("error").get("code").getAsString());
        assertTrue(platform.consoleCommands.isEmpty());
    }

    @Test
    void consoleExecWhenEnabled() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        platform = new Fakes.FakePlatform();
        platform.console = true;
        start(fast(), c -> c.setConsoleEnabled(true));
        waitFor("welcome", () -> client.isConnected());
        assertTrue(backend.hellos().get(0).data().getAsJsonArray("capabilities").toString().contains("console"));

        JsonObject reply = backend.request("console.exec", JsonParser.parseString("{\"command\":\"/list\"}").getAsJsonObject())
                .get(5, TimeUnit.SECONDS);
        assertTrue(reply.get("ok").getAsBoolean());
        JsonArray output = reply.getAsJsonObject("result").getAsJsonArray("output");
        assertEquals("ran list", output.get(0).getAsString());
        assertEquals("ok", output.get(1).getAsString(), "colour codes stripped");
        assertEquals(List.of("list"), platform.consoleCommands);

        JsonObject unsafe = backend.request("console.exec", JsonParser.parseString("{\"command\":\"say a\\nstop\"}").getAsJsonObject())
                .get(5, TimeUnit.SECONDS);
        assertEquals("invalid_params", unsafe.getAsJsonObject("error").get("code").getAsString());
        assertEquals(1, platform.consoleCommands.size());
    }

    @Test
    void heartbeatPingsCarryPlayerCountsAndBackendPingGetsPong() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        backend.heartbeatIntervalMs = 100;
        platform = new Fakes.FakePlatform();
        platform.online.add("Alex");
        start(fast());
        waitFor("pings", () -> backend.messages("ping").size() >= 2);
        JsonObject ping = backend.messages("ping").get(0).data();
        assertEquals(1, ping.get("online").getAsInt());
        assertEquals(100, ping.get("maxPlayers").getAsInt());

        String id = backend.ping();
        waitFor("pong", () -> backend.messages("pong").stream().anyMatch(p -> id.equals(p.re())));
    }

    @Test
    void playerEventsDriveOnlineOnlyPushAndStore() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        platform = new Fakes.FakePlatform();
        platform.online.add("Alice");
        start(fast());
        waitFor("welcome", () -> client.isConnected());
        waitFor("snapshot", () -> !backend.events("players.snapshot").isEmpty());
        JsonArray players = backend.events("players.snapshot").get(0).data().getAsJsonArray("players");
        assertEquals("Alice", players.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals("minecraft_java", players.get(0).getAsJsonObject().getAsJsonObject("identity").get("type").getAsString());

        backend.enqueueAndPush("cmd_carol", "give Carol x", "Carol");
        Thread.sleep(200);
        assertEquals("pending", backend.cmd("cmd_carol").state, "Carol is offline: not pushed");

        platform.online.add("Carol");
        client.onPlayerJoin("Carol", new PlayerIdentity(PlayerIdentity.MINECRAFT_JAVA, "Carol"));
        waitFor("carol delivered", () -> "acked".equals(backend.cmd("cmd_carol").state));
        assertEquals(1, executedCount("give Carol x"));
        assertEquals(1, backend.events("player.join").size());
        waitFor("player info", () -> backend.requests("player.info").stream()
                .anyMatch(r -> "Carol".equals(Json.str(r.data(), "name"))));
        waitFor("chest", () -> backend.requests("store.chest").stream()
                .anyMatch(r -> "Carol".equals(Json.str(r.data(), "name"))));

        client.onPlayerQuit("Carol", new PlayerIdentity(PlayerIdentity.MINECRAFT_JAVA, "Carol"));
        waitFor("quit", () -> backend.events("player.quit").size() == 1);
    }

    @Test
    void storeRequestsUpdateMarketAndPurchaseRefreshesChest() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        start(fast());
        waitFor("welcome", () -> client.isConnected());

        client.getProducts();
        waitFor("products", () -> !backend.requests("store.products").isEmpty());

        client.purchaseProduct("Steve", null, "p1");
        waitFor("purchase", () -> !backend.requests("store.purchase").isEmpty());
        assertEquals("p1", Json.str(backend.requests("store.purchase").get(0).data(), "productId"));
        waitFor("refresh after purchase", () -> backend.requests("store.chest").stream()
                .anyMatch(r -> "Steve".equals(Json.str(r.data(), "name"))));

        client.useChestItem("Steve", null, "chest_1");
        waitFor("use", () -> backend.requests("store.chest_use").stream()
                .anyMatch(r -> "chest_1".equals(Json.str(r.data(), "chestItemId"))));
    }

    @Test
    void playtimeSamplesAreAckedAfterRoundTrip() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        platform = new Fakes.FakePlatform();
        platform.playerStats = true;
        start(fast());
        waitFor("welcome", () -> client.isConnected());

        JsonObject data = JsonParser.parseString("{\"samples\":[{\"uuid\":\"u1\",\"playSeconds\":60,\"afkSeconds\":0,"
                + "\"lastSeen\":5,\"sampledAt\":5,\"reason\":\"interval\"}]}").getAsJsonObject();
        assertTrue(client.sendPlayerStats(data));
        waitFor("stats ack", () -> !statsAcks.isEmpty());
        assertEquals(List.of("u1:5"), statsAcks.get(0));
        assertEquals(1, backend.events("player.stats").size());
    }

    @Test
    void ackFlushHonoursWelcomeBatchSize() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        start(fast());
        waitFor("welcome", () -> client.isConnected());
        Thread.sleep(100);
        for (int i = 0; i < 150; i++) backend.enqueueAndPush("cmd_b" + i, "say " + i, null);
        waitFor("all acked", () -> {
            for (int i = 0; i < 150; i++) if (!"acked".equals(backend.cmd("cmd_b" + i).state)) return false;
            return true;
        });
        for (Envelope ack : backend.messages("ack")) {
            assertTrue(ack.data().getAsJsonArray("acks").size() <= 100, "at most maxBatch acks per message");
        }
        assertEquals(150, ackedEntries());
        assertEquals(Set.copyOf(platform.executed).size(), 150);
    }

    @Test
    void settingsUpdatedRefreshesRemotePrefixes() throws Exception {
        backend = FakeV3Backend.startNew(TOKEN);
        start(fast());
        waitFor("welcome", () -> client.isConnected());
        JsonObject data = JsonParser.parseString("{\"settings\":{\"allowedCommandPrefixes\":[\"lp user\"]}}").getAsJsonObject();
        backend.current().send("event", null, "settings.updated", data);
        waitFor("prefixes", () -> auth != null && auth.allowedCommandPrefixes().equals(List.of("lp user")));

        backend.enqueueAndPush("cmd_p", "op Notch", null);
        waitFor("nack", () -> "nacked".equals(backend.cmd("cmd_p").state));
        assertEquals(CommandGuard.REASON_PREFIX_NOT_ALLOWED, backend.cmd("cmd_p").result);
    }
}
