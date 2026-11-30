package net.crafter.plugin.core.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.crafter.plugin.core.connect.HttpTransport;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * HTTP fallback endpoints (backend docs/architecture/game-connectors.md sections 4.3-4.5) with the server token:
 * {@code POST /plugin/v2/events}, {@code GET /plugin/v2/commands?wait=25}, {@code POST /plugin/v2/acks}, plus the
 * public store statistics. A 401 means the token was revoked. Response bodies and headers are never logged.
 */
final class HttpApi {
    static final int MAX_WAIT_SECONDS = 25;
    static final int MAX_EVENTS = 50;
    static final int MAX_POLL_PLAYERS = 200;

    /** HTTP 401: the server token was revoked. */
    static final class TokenRevokedException extends Exception {
        TokenRevokedException() {
            super("server_token_invalid", null, false, false);
        }
    }

    /** Network failure, 5xx, 429 or an unreadable body. */
    static final class UnreachableException extends Exception {
        UnreachableException(String message) {
            super(message, null, false, false);
        }
    }

    private final String base;
    private final String token;
    private final HttpTransport http;

    HttpApi(String httpBase, String token, HttpTransport http) {
        this.base = httpBase.endsWith("/") ? httpBase.substring(0, httpBase.length() - 1) : httpBase;
        this.token = token;
        this.http = http;
    }

    /** Sends up to 50 events; returns {@code results} (one array of protocol 2 replies per event). */
    JsonArray events(List<JsonObject> events) throws TokenRevokedException, UnreachableException {
        JsonArray list = new JsonArray();
        for (int i = 0; i < events.size() && i < MAX_EVENTS; i++) list.add(events.get(i));
        JsonObject body = new JsonObject();
        body.add("events", list);
        JsonObject json = call("POST", "/plugin/v2/events", body.toString(), null);
        JsonArray results = Json.arr(json, "results");
        return results == null ? new JsonArray() : results;
    }

    static JsonObject event(String name, JsonObject data) {
        JsonObject event = new JsonObject();
        event.addProperty("event", name);
        event.add("data", data == null ? new JsonObject() : data);
        return event;
    }

    /**
     * Long poll for commands. {@code players}: identities of the players online now ({@code null} = every command, an
     * empty list = only player-less commands).
     */
    List<JsonObject> commands(int waitSeconds, Collection<String> players) throws TokenRevokedException, UnreachableException {
        int wait = Math.max(0, Math.min(MAX_WAIT_SECONDS, waitSeconds));
        StringBuilder path = new StringBuilder("/plugin/v2/commands?limit=50&wait=").append(wait);
        if (players != null) {
            path.append("&players=");
            boolean first = true;
            for (String player : players) {
                if (!first) path.append(',');
                path.append(URLEncoder.encode(player, StandardCharsets.UTF_8));
                first = false;
            }
        }
        JsonObject json = call("GET", path.toString(), null, Duration.ofSeconds(wait + 15L));
        List<JsonObject> commands = new ArrayList<>();
        JsonArray list = Json.arr(json, "commands");
        if (list != null) {
            for (JsonElement item : list) {
                if (item.isJsonObject()) commands.add(item.getAsJsonObject());
            }
        }
        return commands;
    }

    /** {@code POST /plugin/v2/acks}; true when the backend accepted the batch. */
    boolean acks(AckOutbox.Batch batch) throws TokenRevokedException, UnreachableException {
        call("POST", "/plugin/v2/acks", batch.toJson().toString(), null);
        return true;
    }

    /** Public store statistics (PlaceholderAPI); null when unavailable. */
    JsonObject statistics(String websiteId) {
        if (websiteId == null || !websiteId.matches("^[A-Za-z0-9_-]{1,64}$")) return null;
        try {
            HttpTransport.Response res = http.send("GET", URI.create(base + "/website/v2/" + websiteId + "/statistics?limit=5"),
                    Map.of(), null);
            if (res.status() != 200) return null;
            JsonObject json = Envelope.object(res.body());
            if (json == null) return null;
            // Some deployments wrap responses in {success, data}
            JsonObject data = Json.obj(json, "data");
            return data != null && !json.has("latest") ? data : json;
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private JsonObject call(String method, String path, String body, Duration timeout)
            throws TokenRevokedException, UnreachableException {
        HttpTransport.Response res;
        try {
            res = http.send(method, URI.create(base + path), Map.of("Authorization", "Bearer " + token), body, timeout);
        } catch (IOException | RuntimeException failed) {
            throw new UnreachableException(failed.getClass().getSimpleName());
        }
        if (res.status() == 401) throw new TokenRevokedException();
        if (res.status() < 200 || res.status() >= 300) throw new UnreachableException("HTTP " + res.status());
        JsonObject json = Envelope.object(res.body());
        return json == null ? new JsonObject() : json;
    }
}
