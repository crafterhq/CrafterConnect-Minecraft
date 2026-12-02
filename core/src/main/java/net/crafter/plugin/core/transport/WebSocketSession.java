package net.crafter.plugin.core.transport;

import com.google.gson.JsonObject;
import net.crafter.plugin.core.platform.CrafterLog;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One protocol 3 WebSocket session (backend docs/architecture/game-connectors.md section 9): {@code hello} with the
 * outbox as {@code resume}, {@code welcome}, {@code ping} / {@code pong} and the dead-socket timer, batched {@code ack}
 * messages that leave the outbox only on {@code response.ok}, requests in both directions, and the outbound rate limit.
 * Game work never runs on the socket thread: commands, requests and events go to the {@link Host}, which hands them to
 * its own executors. Never logs the token or the request headers.
 *
 * <p>A backend that answers the upgrade in protocol 2 ({@code auth_success}) ends the session with
 * {@link ReconnectPolicy#PROTOCOL_UNSUPPORTED}, like close {@code 4004}.</p>
 */
final class WebSocketSession implements WebSocket.Listener {
    /** Inbound messages larger than this are dropped (the backend never sends anything near it). */
    static final int MAX_INBOUND_CHARS = 1 << 20;
    /** Requests outstanding per direction (section 9.9). */
    static final int MAX_PENDING_REQUESTS = 16;

    /** What the session needs from the plugin. Called from socket and timer threads: hand game work off. */
    interface Host {
        /** {@code hello.data} without {@code resume}. */
        JsonObject helloData();

        /** {@code welcome} arrived and the resume acks are confirmed. */
        void welcomed(WebSocketSession session, Welcome welcome);

        /** {@code command.data} (same body as {@code GET /plugin/v2/commands}). */
        void commandPushed(WebSocketSession session, JsonObject command);

        /** Backend → plugin request; the result (or a {@link RequestFailedException}) becomes the response. */
        CompletableFuture<JsonObject> requestReceived(WebSocketSession session, String method, JsonObject data);

        void eventReceived(WebSocketSession session, String name, JsonObject data);

        /** {@code ping.data}: {@code online}, {@code maxPlayers}. */
        JsonObject pingData();

        CrafterLog log();
    }

    /**
     * How the session ended.
     *
     * @param code         close code from the backend, or {@link ReconnectPolicy#ABNORMAL} for network failures,
     *                     timeouts and refused upgrades
     * @param welcomed     whether it reached {@code welcome}
     * @param uptimeMillis time since {@code welcome} (0 without one)
     */
    record End(int code, String reason, boolean welcomed, long uptimeMillis) {
    }

    private final Host host;
    private final HttpClient http;
    private final URI uri;
    private final String token;
    private final String userAgent;
    private final AckOutbox outbox;
    private final ScheduledExecutorService scheduler;
    private final Timings timings;
    private final CrafterLog log;

    private final CompletableFuture<End> ended = new CompletableFuture<>();
    private final CompletableFuture<Welcome> welcomedFuture = new CompletableFuture<>();
    private final AtomicLong ids = new AtomicLong();
    private final Map<String, AckOutbox.Batch> ackBatches = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<JsonObject>> pendingRequests = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Void>> pendingPongs = new ConcurrentHashMap<>();
    private final AtomicInteger inboundRequests = new AtomicInteger();
    private final List<ScheduledFuture<?>> timers = new CopyOnWriteArrayList<>();
    private final AtomicBoolean flushScheduled = new AtomicBoolean();
    private final Object stateLock = new Object();
    private final Object sendLock = new Object();
    /** Only touched by listener callbacks, which the WebSocket calls one at a time. */
    private final StringBuilder inbound = new StringBuilder();
    private boolean discarding;

    private CompletableFuture<?> sendChain = CompletableFuture.completedFuture(null);
    private double tokens = -1;
    private long tokensAt;
    private AckOutbox.Batch resumeBatch;
    private volatile WebSocket socket;
    private volatile Welcome welcome = Welcome.defaults();
    private volatile boolean welcomed;
    private volatile long welcomedAtNanos;
    private volatile long lastInboundNanos = System.nanoTime();

    WebSocketSession(Host host, HttpClient http, URI uri, String token, String userAgent, AckOutbox outbox,
                     ScheduledExecutorService scheduler, Timings timings) {
        this.host = host;
        this.http = http;
        this.uri = uri;
        this.token = token;
        this.userAgent = userAgent;
        this.outbox = outbox;
        this.scheduler = scheduler;
        this.timings = timings;
        this.log = host.log();
    }

    /** Connects and says hello; the future completes once, when the session is over. */
    CompletableFuture<End> open() {
        CompletableFuture<WebSocket> connecting;
        try {
            connecting = http.newWebSocketBuilder()
                    .connectTimeout(timings.connectTimeout)
                    .header("Authorization", "Bearer " + token)
                    .header("User-Agent", userAgent)
                    .buildAsync(uri, this);
        } catch (RuntimeException invalid) {
            end(ReconnectPolicy.ABNORMAL, "connect failed (" + invalid.getClass().getSimpleName() + ")", true);
            return ended;
        }
        connecting
                .orTimeout(timings.connectTimeout.toMillis() + 2000, TimeUnit.MILLISECONDS)
                .whenComplete((ws, error) -> {
                    if (error != null) {
                        end(ReconnectPolicy.ABNORMAL, "connect failed (" + describe(error) + ")", true);
                        return;
                    }
                    socket = ws;
                    if (ended.isDone()) {
                        ws.abort();
                        return;
                    }
                    sendHello();
                    schedule(() -> {
                        if (!welcomed) end(ReconnectPolicy.ABNORMAL, "no welcome in time", true);
                    }, timings.welcomeTimeout.toMillis());
                });
        return ended;
    }

    CompletableFuture<End> ended() {
        return ended;
    }

    /** Completes with the {@code welcome}, or exceptionally when the session ends without one. */
    CompletableFuture<Welcome> welcomed() {
        return welcomedFuture;
    }

    boolean isWelcomed() {
        return welcomed && !ended.isDone();
    }

    Welcome welcome() {
        return welcome;
    }

    /** Closes the session normally (shutdown or switch); the end code is 1000. */
    void close() {
        WebSocket ws = socket;
        end(ReconnectPolicy.NORMAL, "closed by the plugin", false);
        if (ws == null) return;
        try {
            ws.sendClose(ReconnectPolicy.NORMAL, "")
                    .orTimeout(1, TimeUnit.SECONDS)
                    .whenComplete((ignored, error) -> ws.abort());
        } catch (RuntimeException alreadyClosed) {
            ws.abort();
        }
    }

    // Sending

    private String nextId() {
        return "c" + ids.incrementAndGet();
    }

    private void sendHello() {
        JsonObject data = host.helloData().deepCopy();
        AckOutbox.Batch batch = outbox.take(Welcome.DEFAULT_MAX_BATCH, Welcome.DEFAULT_MAX_BATCH);
        synchronized (stateLock) {
            resumeBatch = batch;
        }
        data.add("resume", batch.toJson());
        if (!send(Envelope.of("hello", nextId(), null, null, data))) {
            end(ReconnectPolicy.ABNORMAL, "hello could not be sent", true);
        }
    }

    /** Sends an event (after {@code welcome}); false when it was not sent. */
    boolean sendEvent(String name, JsonObject data) {
        return send(Envelope.of("event", nextId(), null, name, data));
    }

    /**
     * Sends a {@code ping} and completes when its {@code pong} arrives: everything sent before it reached the backend.
     * Used for fire-and-forget events that must not be lost (playtime samples).
     */
    CompletableFuture<Void> roundTrip() {
        CompletableFuture<Void> done = new CompletableFuture<>();
        String id = nextId();
        pendingPongs.put(id, done);
        if (!send(Envelope.of("ping", id, null, null, safePingData()))) {
            pendingPongs.remove(id);
            done.completeExceptionally(new RequestFailedException(RequestFailedException.NOT_CONNECTED, null));
            return done;
        }
        schedule(() -> {
            CompletableFuture<Void> pending = pendingPongs.remove(id);
            if (pending != null) pending.completeExceptionally(new RequestFailedException(RequestFailedException.TIMEOUT, null));
        }, welcome.requestTimeoutMs());
        return done;
    }

    /**
     * Queues one message. Only {@code hello} goes out before {@code welcome}. Messages above the backend's size limit
     * are not sent. Sends are serialized (one outstanding send at a time) and paced by the welcome's rate limit.
     */
    boolean send(Envelope message) {
        if (ended.isDone()) return false;
        if (!welcomed && !"hello".equals(message.type())) return false;
        WebSocket ws = socket;
        if (ws == null) return false;
        String json = message.toJson();
        int bytes = json.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > welcome.maxMessageBytes()) {
            log.warn("[CrafterConnect] A " + message.type() + " message is too big (" + bytes + " bytes); not sent.");
            return false;
        }
        synchronized (sendLock) {
            final long notBefore = System.nanoTime() + reserveSendSlot();
            sendChain = sendChain
                    .handle((ignored, previousError) -> null)
                    .thenCompose(ignored -> {
                        long waitNanos = notBefore - System.nanoTime();
                        if (waitNanos <= 0) return ws.sendText(json, true);
                        return CompletableFuture.runAsync(() -> {
                                }, CompletableFuture.delayedExecutor(waitNanos, TimeUnit.NANOSECONDS))
                                .thenCompose(nothing -> ws.sendText(json, true));
                    })
                    .whenComplete((ignored, error) -> {
                        if (error != null) end(ReconnectPolicy.ABNORMAL, "send failed (" + describe(error) + ")", true);
                    });
        }
        return true;
    }

    /** Token bucket (rate per second, burst) from {@code welcome}: nanoseconds this message has to wait. */
    private long reserveSendSlot() {
        double rate = Math.max(1, welcome.ratePerSecond());
        double burst = Math.max(1, welcome.burst());
        long now = System.nanoTime();
        if (tokens < -0.5 && tokensAt == 0) {
            tokens = burst;
        } else {
            tokens = Math.min(burst, tokens + (now - tokensAt) / 1e9 * rate);
        }
        tokensAt = now;
        tokens -= 1;
        if (tokens >= 0) return 0;
        return (long) Math.ceil(-tokens / rate * 1e9);
    }

    // Acks

    /** Sends the outbox in {@code ack} batches after {@code delayMillis} (acks ready within the window go together). */
    void scheduleFlush(long delayMillis) {
        if (!isWelcomed()) return;
        if (!flushScheduled.compareAndSet(false, true)) return;
        try {
            scheduler.schedule(() -> {
                flushScheduled.set(false);
                flushAcks();
            }, Math.max(0, delayMillis), TimeUnit.MILLISECONDS);
        } catch (RuntimeException shuttingDown) {
            flushScheduled.set(false);
        }
    }

    private void flushAcks() {
        while (isWelcomed()) {
            int max = welcome.maxBatch();
            AckOutbox.Batch batch = outbox.take(max, max);
            if (batch.isEmpty()) return;
            String id = nextId();
            ackBatches.put(id, batch);
            if (!send(Envelope.of("ack", id, null, null, batch.toJson()))) {
                ackBatches.remove(id);
                outbox.release(batch);
                return;
            }
        }
    }

    // Requests

    /** Plugin → backend request (section 9.9); fails with {@link RequestFailedException}. */
    CompletableFuture<JsonObject> request(String method, JsonObject data) {
        CompletableFuture<JsonObject> result = new CompletableFuture<>();
        if (!isWelcomed()) {
            result.completeExceptionally(new RequestFailedException(RequestFailedException.NOT_CONNECTED, null));
            return result;
        }
        if (pendingRequests.size() >= MAX_PENDING_REQUESTS) {
            result.completeExceptionally(new RequestFailedException(RequestFailedException.BUSY, null));
            return result;
        }
        String id = nextId();
        pendingRequests.put(id, result);
        if (!send(Envelope.of("request", id, null, method, data == null ? new JsonObject() : data))) {
            pendingRequests.remove(id);
            result.completeExceptionally(new RequestFailedException(RequestFailedException.NOT_CONNECTED, null));
            return result;
        }
        schedule(() -> {
            if (pendingRequests.remove(id, result)) {
                result.completeExceptionally(new RequestFailedException(RequestFailedException.TIMEOUT, null));
            }
        }, welcome.requestTimeoutMs());
        return result;
    }

    private void answer(Envelope request) {
        if (inboundRequests.incrementAndGet() > MAX_PENDING_REQUESTS) {
            inboundRequests.decrementAndGet();
            respondError(request.id(), RequestFailedException.BUSY, "Too many requests");
            return;
        }
        CompletableFuture<JsonObject> result;
        try {
            result = host.requestReceived(this, request.name(), request.data());
        } catch (RuntimeException error) {
            result = CompletableFuture.failedFuture(error);
        }
        AtomicBoolean answered = new AtomicBoolean();
        result.orTimeout(welcome.requestTimeoutMs(), TimeUnit.MILLISECONDS).whenComplete((value, error) -> {
            if (!answered.compareAndSet(false, true)) return;
            inboundRequests.decrementAndGet();
            if (error == null) {
                JsonObject body = new JsonObject();
                body.addProperty("ok", true);
                body.add("result", value == null ? new JsonObject() : value);
                send(Envelope.of("response", nextId(), request.id(), null, body));
                return;
            }
            Throwable cause = unwrap(error);
            if (cause instanceof RequestFailedException failed) {
                respondError(request.id(), failed.code(), failed.getMessage());
            } else if (cause instanceof TimeoutException) {
                respondError(request.id(), RequestFailedException.TIMEOUT, null);
            } else {
                respondError(request.id(), RequestFailedException.FAILED, cause.getClass().getSimpleName());
            }
        });
    }

    private void respondError(String re, String code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message == null ? code : message);
        JsonObject body = new JsonObject();
        body.addProperty("ok", false);
        body.add("error", error);
        send(Envelope.of("response", nextId(), re, null, body));
    }

    // Heartbeat

    private void startHeartbeat(Welcome current) {
        long interval = current.heartbeatIntervalMs();
        long check = Math.max(20, Math.min(1000, current.heartbeatTimeoutMs() / 10));
        try {
            timers.add(scheduler.scheduleAtFixedRate(this::heartbeat, interval, interval, TimeUnit.MILLISECONDS));
            timers.add(scheduler.scheduleAtFixedRate(this::checkAlive, check, check, TimeUnit.MILLISECONDS));
        } catch (RuntimeException shuttingDown) {
            end(ReconnectPolicy.ABNORMAL, "timer unavailable", true);
        }
    }

    private JsonObject safePingData() {
        try {
            JsonObject data = host.pingData();
            return data == null ? new JsonObject() : data;
        } catch (RuntimeException error) {
            return new JsonObject();
        }
    }

    private void heartbeat() {
        if (!isWelcomed()) return;
        send(Envelope.of("ping", nextId(), null, null, safePingData()));
        if (outbox.hasUnsent()) scheduleFlush(0);
    }

    private void checkAlive() {
        long silentMs = (System.nanoTime() - lastInboundNanos) / 1_000_000;
        if (silentMs > welcome.heartbeatTimeoutMs()) {
            log.warn("[CrafterConnect] Nothing received from Crafter for " + (silentMs / 1000) + "s; reconnecting.");
            end(ReconnectPolicy.ABNORMAL, "heartbeat timeout", true);
        }
    }

    private void schedule(Runnable task, long delayMillis) {
        try {
            timers.add(scheduler.schedule(task, Math.max(0, delayMillis), TimeUnit.MILLISECONDS));
        } catch (RuntimeException shuttingDown) {
            // the session ends with the scheduler
        }
    }

    // Listener

    @Override
    public void onOpen(WebSocket webSocket) {
        socket = webSocket;
        lastInboundNanos = System.nanoTime();
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        lastInboundNanos = System.nanoTime();
        if (!discarding) {
            inbound.append(data);
            if (inbound.length() > MAX_INBOUND_CHARS) {
                inbound.setLength(0);
                discarding = true;
                log.warn("[CrafterConnect] Dropped an oversized message from Crafter.");
            }
        }
        if (last) {
            String text = discarding ? null : inbound.toString();
            inbound.setLength(0);
            discarding = false;
            if (text != null) {
                try {
                    handle(text);
                } catch (RuntimeException error) {
                    log.debug("[CrafterConnect] Could not handle a message: " + error.getClass().getSimpleName());
                }
            }
        }
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
        lastInboundNanos = System.nanoTime();
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
        // The WebSocket answers protocol pings with a pong by itself
        lastInboundNanos = System.nanoTime();
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
        lastInboundNanos = System.nanoTime();
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        // Returning null lets the WebSocket answer the close and shut the connection
        end(statusCode, reason, false);
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        end(ReconnectPolicy.ABNORMAL, "connection error (" + describe(error) + ")", true);
    }

    private void handle(String text) {
        Envelope message;
        try {
            message = Envelope.parse(text);
        } catch (IllegalArgumentException notV3) {
            handleLegacy(text);
            return;
        }
        if (!welcomed) {
            if ("welcome".equals(message.type())) onWelcome(message);
            else if ("error".equals(message.type())) onError(message);
            else log.debug("[CrafterConnect] Ignored " + message.type() + " before welcome.");
            return;
        }
        switch (message.type()) {
            case "ping" -> send(Envelope.of("pong", nextId(), message.id(), null, new JsonObject()));
            case "pong" -> {
                CompletableFuture<Void> pending = message.re() == null ? null : pendingPongs.remove(message.re());
                if (pending != null) pending.complete(null);
            }
            case "welcome" -> {
                // duplicate welcome
            }
            case "command" -> host.commandPushed(this, message.data());
            case "response" -> onResponse(message);
            case "request" -> {
                if (message.name() == null || message.name().isEmpty()) {
                    respondError(message.id(), RequestFailedException.INVALID_PARAMS, "Request without a method name");
                } else {
                    answer(message);
                }
            }
            case "event" -> {
                if (message.name() != null) host.eventReceived(this, message.name(), message.data());
            }
            case "error" -> onError(message);
            default -> log.debug("[CrafterConnect] Ignored unknown message type " + message.type() + ".");
        }
    }

    /**
     * A frame that is not protocol 3. Before {@code welcome}, {@code auth_success} means the backend predates protocol 3
     * and treated this socket as protocol 2; a protocol 2 {@code server_token_invalid} error is a revocation.
     */
    private void handleLegacy(String text) {
        JsonObject json = Envelope.object(text);
        String type = Json.str(json, "type");
        if (welcomed || type == null) {
            log.debug("[CrafterConnect] Ignored a message that is not protocol 3.");
            return;
        }
        switch (type) {
            case "auth_success", "auth_ok" -> end(ReconnectPolicy.PROTOCOL_UNSUPPORTED, "backend speaks protocol 2", true);
            case "error" -> {
                if ("server_token_invalid".equals(Json.str(json, "code"))) {
                    end(ReconnectPolicy.TOKEN_INVALID, "server_token_invalid", true);
                }
            }
            default -> log.debug("[CrafterConnect] Ignored a message that is not protocol 3.");
        }
    }

    private void onWelcome(Envelope message) {
        Welcome received = Welcome.fromData(message.data());
        synchronized (stateLock) {
            if (ended.isDone()) return;
            welcome = received;
            welcomedAtNanos = System.nanoTime();
            welcomed = true;
            // Resume acks were applied before the welcome
            outbox.confirm(resumeBatch);
            resumeBatch = null;
        }
        startHeartbeat(received);
        host.welcomed(this, received);
        welcomedFuture.complete(received);
        scheduleFlush(0);
    }

    private void onResponse(Envelope message) {
        String re = message.re();
        if (re == null) return;
        JsonObject data = message.data();
        boolean ok = Boolean.TRUE.equals(Json.bool(data, "ok"));
        AckOutbox.Batch batch = ackBatches.remove(re);
        if (batch != null) {
            if (ok) {
                outbox.confirm(batch);
            } else {
                outbox.release(batch); // retried on the next heartbeat
                log.warn("[CrafterConnect] Crafter did not accept an ack batch (" + errorCode(data) + "); retrying later.");
            }
            return;
        }
        CompletableFuture<JsonObject> pending = pendingRequests.remove(re);
        if (pending == null) return;
        if (ok) {
            JsonObject result = Json.obj(data, "result");
            pending.complete(result == null ? new JsonObject() : result);
        } else {
            pending.completeExceptionally(new RequestFailedException(errorCode(data), Json.str(Json.obj(data, "error"), "message")));
        }
    }

    private void onError(Envelope message) {
        String code = Json.str(message.data(), "code");
        if (code == null) code = "unknown";
        if ("server_token_invalid".equals(code)) {
            log.debug("[CrafterConnect] Crafter rejected the server token.");
        } else {
            log.warn("[CrafterConnect] Crafter rejected a message (" + code + ").");
        }
        String re = message.re();
        if (re == null) return;
        AckOutbox.Batch batch = ackBatches.remove(re);
        if (batch != null) outbox.release(batch);
        CompletableFuture<JsonObject> pending = pendingRequests.remove(re);
        if (pending != null) pending.completeExceptionally(new RequestFailedException(code, Json.str(message.data(), "message")));
    }

    private static String errorCode(JsonObject data) {
        String code = Json.str(Json.obj(data, "error"), "code");
        return code == null ? RequestFailedException.FAILED : code;
    }

    // Ending

    private void end(int code, String reason, boolean abort) {
        End end;
        AckOutbox.Batch resume;
        synchronized (stateLock) {
            if (ended.isDone()) return;
            long uptime = welcomed ? (System.nanoTime() - welcomedAtNanos) / 1_000_000 : 0;
            end = new End(code, reason == null ? "" : reason, welcomed, uptime);
            ended.complete(end);
            resume = resumeBatch;
            resumeBatch = null;
        }
        for (ScheduledFuture<?> timer : timers) timer.cancel(false);
        timers.clear();
        // Unconfirmed acks stay in the outbox for the next hello.resume (or HTTP)
        if (resume != null) outbox.release(resume);
        for (String id : List.copyOf(ackBatches.keySet())) {
            AckOutbox.Batch batch = ackBatches.remove(id);
            if (batch != null) outbox.release(batch);
        }
        RequestFailedException gone = new RequestFailedException(RequestFailedException.NOT_CONNECTED, null);
        for (String id : List.copyOf(pendingRequests.keySet())) {
            CompletableFuture<JsonObject> pending = pendingRequests.remove(id);
            if (pending != null) pending.completeExceptionally(gone);
        }
        for (String id : List.copyOf(pendingPongs.keySet())) {
            CompletableFuture<Void> pending = pendingPongs.remove(id);
            if (pending != null) pending.completeExceptionally(gone);
        }
        welcomedFuture.completeExceptionally(new RequestFailedException(RequestFailedException.NOT_CONNECTED, end.reason()));
        WebSocket ws = socket;
        if (abort && ws != null) ws.abort();
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** Exception type only: messages may carry the URL, never headers, but logs stay minimal. */
    private static String describe(Throwable error) {
        return unwrap(error).getClass().getSimpleName();
    }
}
