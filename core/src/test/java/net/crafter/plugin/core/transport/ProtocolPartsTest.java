package net.crafter.plugin.core.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.crafter.plugin.core.delivery.CommandStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Protocol 3 building blocks without a socket: envelope, welcome, close-code policy, backoff, ack outbox. */
class ProtocolPartsTest {

    @Test
    void envelopeRoundTripLeavesOutNullFields() {
        JsonObject data = new JsonObject();
        data.addProperty("online", 3);
        Envelope ping = new Envelope("ping", "c1", 1764500025000L, null, null, data);
        JsonObject json = JsonParser.parseString(ping.toJson()).getAsJsonObject();
        assertEquals(3, json.get("v").getAsInt());
        assertEquals("ping", json.get("type").getAsString());
        assertEquals("c1", json.get("id").getAsString());
        assertEquals(1764500025000L, json.get("ts").getAsLong());
        assertFalse(json.has("re"));
        assertFalse(json.has("name"));
        assertEquals(3, json.getAsJsonObject("data").get("online").getAsInt());

        Envelope back = Envelope.parse(ping.toJson());
        assertEquals(ping, back);
    }

    @Test
    void envelopeParseIgnoresUnknownFieldsAndDefaultsData() {
        Envelope e = Envelope.parse("{\"v\":3,\"type\":\"pong\",\"id\":\"s5\",\"re\":\"c4\",\"extra\":{\"x\":1}}");
        assertEquals("pong", e.type());
        assertEquals("c4", e.re());
        assertEquals(0, e.ts());
        assertNotNull(e.data());
        assertEquals(0, e.data().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not json",
            "[]",
            "{\"type\":\"welcome\",\"id\":\"s1\"}",
            "{\"v\":2,\"type\":\"welcome\",\"id\":\"s1\"}",
            "{\"v\":3,\"id\":\"s1\"}",
            "{\"v\":3,\"type\":\"welcome\"}",
            "{\"type\":\"auth_success\",\"payload\":{}}"
    })
    void envelopeRejectsNonProtocol3(String text) {
        assertThrows(IllegalArgumentException.class, () -> Envelope.parse(text));
    }

    @Test
    void messageIdRule() {
        assertTrue(Envelope.isValidId("c1"));
        assertTrue(Envelope.isValidId("m_01HF8Q2V3T:a.b-c"));
        assertFalse(Envelope.isValidId(""));
        assertFalse(Envelope.isValidId("a b"));
        assertFalse(Envelope.isValidId("x".repeat(65)));
    }

    @Test
    void welcomeReadsTimersLimitsAndSettings() {
        JsonObject data = JsonParser.parseString("{\"protocol\":3,\"sessionId\":\"ws_1\",\"websiteId\":\"w\",\"serverId\":\"s\","
                + "\"identityType\":\"minecraft_java\",\"capabilities\":[\"players\",\"store\"],"
                + "\"heartbeat\":{\"intervalMs\":20000,\"timeoutMs\":60000},"
                + "\"limits\":{\"maxMessageBytes\":32768,\"maxBatch\":50,\"maxInflightCommands\":10,\"ratePerSecond\":5,"
                + "\"burst\":10,\"requestTimeoutMs\":5000},\"settings\":{\"allowedCommandPrefixes\":[\"lp user\"]}}").getAsJsonObject();
        Welcome w = Welcome.fromData(data);
        assertEquals("ws_1", w.sessionId());
        assertEquals("w", w.websiteId());
        assertEquals("s", w.serverId());
        assertEquals("minecraft_java", w.identityType());
        assertTrue(w.accepted("players"));
        assertTrue(w.accepted("store"));
        assertFalse(w.accepted("console"));
        assertEquals(List.of("lp user"), w.allowedCommandPrefixes());
        assertEquals(20000, w.heartbeatIntervalMs());
        assertEquals(60000, w.heartbeatTimeoutMs());
        assertEquals(32768, w.maxMessageBytes());
        assertEquals(50, w.maxBatch());
        assertEquals(10, w.maxInflightCommands());
        assertEquals(5, w.ratePerSecond());
        assertEquals(10, w.burst());
        assertEquals(5000, w.requestTimeoutMs());
    }

    @Test
    void welcomeFallsBackToProtocolDefaults() {
        Welcome w = Welcome.fromData(JsonParser.parseString("{\"heartbeat\":{\"intervalMs\":-1},\"limits\":{\"maxBatch\":\"x\"}}").getAsJsonObject());
        assertEquals(Welcome.DEFAULT_HEARTBEAT_INTERVAL_MS, w.heartbeatIntervalMs());
        assertEquals(Welcome.DEFAULT_HEARTBEAT_TIMEOUT_MS, w.heartbeatTimeoutMs());
        assertEquals(Welcome.DEFAULT_MAX_BATCH, w.maxBatch());
        assertEquals(Welcome.DEFAULT_MAX_MESSAGE_BYTES, w.maxMessageBytes());
        assertEquals(Welcome.DEFAULT_REQUEST_TIMEOUT_MS, w.requestTimeoutMs());
        assertTrue(w.capabilities().isEmpty());
    }

    private static Timings fixedJitter() {
        Timings t = Timings.defaults();
        t.jitter = () -> 1.0;
        return t;
    }

    @Test
    void backoffDoublesUpToSixtySecondsWithJitter() {
        Timings t = fixedJitter();
        assertEquals(Duration.ofSeconds(1), t.backoff(1));
        assertEquals(Duration.ofSeconds(2), t.backoff(2));
        assertEquals(Duration.ofSeconds(32), t.backoff(6));
        assertEquals(Duration.ofSeconds(60), t.backoff(7));
        assertEquals(Duration.ofSeconds(60), t.backoff(1000));
        t.jitter = () -> 0.5;
        assertEquals(Duration.ofMillis(500), t.backoff(1));
        t.jitter = () -> 7.0; // clamped
        assertEquals(Duration.ofSeconds(4), t.backoff(3));
    }

    /** Section 9.11: every close code and what the plugin does */
    @ParameterizedTest
    @CsvSource({
            // code, welcomed, action, delay ms (attempt 1, jitter 1.0), counts toward HTTP fallback
            "1000, true,  RECONNECT, 1000, false",
            "1001, true,  RECONNECT, 1000, false",
            "1006, false, RECONNECT, 1000, true",
            "1006, true,  RECONNECT, 1000, false",
            "1009, true,  RECONNECT, 1000, false",
            "1011, true,  RECONNECT, 1000, false",
            "4000, false, RECONNECT, 1000, true",
            "4001, true,  STOP,      0,    false",
            "4002, false, RECONNECT, 1000, true",
            "4003, false, RECONNECT, 300000, false",
            "4004, false, PROTOCOL_2, 1800000, false",
            "4008, true,  RECONNECT, 30000, false",
            "4009, true,  RECONNECT, 60000, false",
            "4010, true,  RECONNECT, 1000, false",
            "4013, false, RECONNECT, 60000, false",
            "4029, false, RECONNECT, 5000, false"
    })
    void closeCodes(int code, boolean welcomed, ReconnectPolicy.Action action, long delayMs, boolean handshakeFailure) {
        ReconnectPolicy.Decision d = ReconnectPolicy.afterClose(code, welcomed, 1, fixedJitter());
        assertEquals(action, d.action());
        assertEquals(delayMs, d.delay().toMillis());
        assertEquals(handshakeFailure, d.handshakeFailure());
    }

    @Test
    void closeCodeMinimumsApplyOnTopOfBackoff() {
        Timings t = fixedJitter();
        assertEquals(Duration.ofSeconds(60), ReconnectPolicy.afterClose(4029, false, 10, t).delay(), "backoff above the minimum");
        assertEquals(Duration.ofSeconds(60), ReconnectPolicy.afterClose(4008, true, 10, t).delay());
    }

    @Test
    void protocol2TokenRevocationStops() {
        Timings t = fixedJitter();
        assertEquals(ReconnectPolicy.Action.STOP, ReconnectPolicy.afterClose(1008, "Invalid server token", false, 1, t).action());
        assertEquals(ReconnectPolicy.Action.RECONNECT, ReconnectPolicy.afterClose(1008, "License Error", false, 1, t).action());
    }

    @Test
    void ackOutboxLeavesOnlyOnConfirmAndSurvivesRelease() {
        CommandStore store = new CommandStore(null);
        store.addOutgoing(CommandStore.Outgoing.ack("cmd_1", "executed"));
        store.addOutgoing(CommandStore.Outgoing.nack("cmd_2", "unsafe_variable"));
        store.addOutgoing(CommandStore.Outgoing.ack("cmd_3", "queued"));
        AckOutbox outbox = new AckOutbox(store);

        AckOutbox.Batch first = outbox.take(1, 100);
        assertEquals(1, first.acks().size());
        assertEquals(1, first.nacks().size());
        assertTrue(outbox.hasUnsent(), "cmd_3 is not in a send");
        AckOutbox.Batch second = outbox.take(100, 100);
        assertEquals("cmd_3", second.acks().get(0).commandId);
        assertTrue(outbox.take(100, 100).isEmpty(), "entries in a send are not taken twice");

        outbox.release(second);
        assertEquals(3, outbox.size());
        outbox.confirm(first);
        assertEquals(1, outbox.size());
        assertEquals("cmd_3", store.outgoing().get(0).commandId);

        JsonObject body = outbox.take(100, 100).toJson();
        JsonArray acks = body.getAsJsonArray("acks");
        assertEquals("queued", acks.get(0).getAsJsonObject().get("status").getAsString());
        assertEquals(0, body.getAsJsonArray("nacks").size());
    }

    @Test
    void consoleOutputIsCappedAndStripped() {
        JsonObject out = ConnectorClient.consoleOutput(List.of("§aThere are 2 players", "b"));
        assertEquals("There are 2 players", out.getAsJsonArray("output").get(0).getAsString());
        assertFalse(out.get("truncated").getAsBoolean());

        List<String> many = new java.util.ArrayList<>();
        for (int i = 0; i < 300; i++) many.add("line " + i);
        JsonObject capped = ConnectorClient.consoleOutput(many);
        assertEquals(ConnectorClient.MAX_CONSOLE_LINES, capped.getAsJsonArray("output").size());
        assertTrue(capped.get("truncated").getAsBoolean());

        assertTrue(ConnectorClient.hasControlCharacter("say a\nop me"));
        assertTrue(ConnectorClient.hasControlCharacter("say  x"));
        assertFalse(ConnectorClient.hasControlCharacter("say hello world"));
    }

    @Test
    void sampleKeysMatchPlaytimeStore() {
        JsonObject data = JsonParser.parseString("{\"samples\":[{\"uuid\":\"u1\",\"sampledAt\":5},{\"uuid\":\"u2\",\"sampledAt\":6}]}").getAsJsonObject();
        assertEquals(List.of("u1:5", "u2:6"), ConnectorClient.sampleKeys(data));
    }

    @Test
    void tokenPrefixOnlyForLogs() {
        assertEquals("cct_Ab12", ConnectorClient.tokenPrefix("cct_Ab12" + "x".repeat(30)));
        assertEquals("cct_", ConnectorClient.tokenPrefix(null));
    }
}
