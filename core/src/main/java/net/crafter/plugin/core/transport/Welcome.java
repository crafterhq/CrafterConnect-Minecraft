package net.crafter.plugin.core.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The backend's {@code welcome} (protocol section 9.4): server identity, accepted capabilities, timers and limits the
 * connector must honour. Missing values fall back to the protocol defaults.
 */
public record Welcome(
        String sessionId,
        String websiteId,
        String serverId,
        String identityType,
        Set<String> capabilities,
        List<String> allowedCommandPrefixes,
        long heartbeatIntervalMs,
        long heartbeatTimeoutMs,
        int maxMessageBytes,
        int maxBatch,
        int maxInflightCommands,
        int ratePerSecond,
        int burst,
        long requestTimeoutMs) {

    public static final long DEFAULT_HEARTBEAT_INTERVAL_MS = 25_000;
    public static final long DEFAULT_HEARTBEAT_TIMEOUT_MS = 75_000;
    public static final int DEFAULT_MAX_MESSAGE_BYTES = 65_536;
    public static final int DEFAULT_MAX_BATCH = 100;
    public static final int DEFAULT_MAX_INFLIGHT = 100;
    public static final int DEFAULT_RATE_PER_SECOND = 20;
    public static final int DEFAULT_BURST = 60;
    public static final long DEFAULT_REQUEST_TIMEOUT_MS = 10_000;

    /** Values used before {@code welcome} arrives. */
    public static Welcome defaults() {
        return new Welcome(null, null, null, null, Set.of(), List.of(), DEFAULT_HEARTBEAT_INTERVAL_MS,
                DEFAULT_HEARTBEAT_TIMEOUT_MS, DEFAULT_MAX_MESSAGE_BYTES, DEFAULT_MAX_BATCH, DEFAULT_MAX_INFLIGHT,
                DEFAULT_RATE_PER_SECOND, DEFAULT_BURST, DEFAULT_REQUEST_TIMEOUT_MS);
    }

    public static Welcome fromData(JsonObject data) {
        Set<String> capabilities = new LinkedHashSet<>();
        JsonArray list = Json.arr(data, "capabilities");
        if (list != null) {
            for (JsonElement item : list) {
                if (item.isJsonPrimitive()) capabilities.add(item.getAsString());
            }
        }
        List<String> prefixes = new ArrayList<>();
        JsonArray remote = Json.arr(Json.obj(data, "settings"), "allowedCommandPrefixes");
        if (remote != null) {
            for (JsonElement item : remote) {
                if (item.isJsonPrimitive()) prefixes.add(item.getAsString());
            }
        }
        JsonObject heartbeat = Json.obj(data, "heartbeat");
        JsonObject limits = Json.obj(data, "limits");
        return new Welcome(
                Json.str(data, "sessionId"),
                Json.str(data, "websiteId"),
                Json.str(data, "serverId"),
                Json.str(data, "identityType"),
                Set.copyOf(capabilities),
                List.copyOf(prefixes),
                Json.positive(heartbeat, "intervalMs", DEFAULT_HEARTBEAT_INTERVAL_MS),
                Json.positive(heartbeat, "timeoutMs", DEFAULT_HEARTBEAT_TIMEOUT_MS),
                (int) Json.positive(limits, "maxMessageBytes", DEFAULT_MAX_MESSAGE_BYTES),
                (int) Json.positive(limits, "maxBatch", DEFAULT_MAX_BATCH),
                (int) Json.positive(limits, "maxInflightCommands", DEFAULT_MAX_INFLIGHT),
                (int) Json.positive(limits, "ratePerSecond", DEFAULT_RATE_PER_SECOND),
                (int) Json.positive(limits, "burst", DEFAULT_BURST),
                Json.positive(limits, "requestTimeoutMs", DEFAULT_REQUEST_TIMEOUT_MS));
    }

    public boolean accepted(String capability) {
        return capabilities.contains(capability);
    }
}
