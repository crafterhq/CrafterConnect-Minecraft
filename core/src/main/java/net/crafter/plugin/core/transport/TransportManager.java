package net.crafter.plugin.core.transport;

import net.crafter.plugin.core.platform.CrafterLog;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Chooses the transport (backend docs/architecture/game-connectors.md sections 9.11 and 9.12). Starts on the protocol
 * 3 WebSocket and reconnects with jittered backoff and the close-code minimums; after 3 failed handshakes in a row it
 * falls back to HTTP long-poll and probes the WebSocket every 5 min. When a probe reaches {@code welcome}, the long poll
 * in flight finishes and its commands run before HTTP stops. Close {@code 4004} (or a backend that answers in protocol
 * 2) switches to the protocol 2 WebSocket and protocol 3 is tried again after 30 min. {@code 4001} or HTTP 401 stops
 * everything. Runs on its own thread.
 */
final class TransportManager {

    /** What the manager drives; implemented by {@link ConnectorClient}. */
    interface Driver {
        WebSocketSession newSession();

        void sessionEnded(WebSocketSession session);

        boolean isRevoked();

        /** {@code 4001} / HTTP 401: stop every transport and tell the admin to run the connect command again. */
        void revokedByBackend();

        void httpStarting();

        /** One HTTP cycle (acks, heartbeat, long poll); returns the number of commands received. */
        int httpCycle(int waitSeconds) throws HttpApi.TokenRevokedException, HttpApi.UnreachableException;

        void httpStopped();

        void startProtocol2();

        /** The protocol 2 client stopped because the token was rejected. */
        boolean protocol2Revoked();

        void stopProtocol2();

        CrafterLog log();
    }

    static final String MODE_CONNECTING = "connecting";
    static final String MODE_WEBSOCKET = "websocket-v3";
    static final String MODE_HTTP = "http";
    static final String MODE_PROTOCOL_2 = "websocket-v2";
    static final String MODE_STOPPED = "stopped";

    private final Driver driver;
    private final Timings timings;
    private final CrafterLog log;
    private final AtomicBoolean stop = new AtomicBoolean();
    private final Object wake = new Object();
    private final Thread thread;

    private volatile WebSocketSession current;
    private volatile WebSocketSession probe;
    private volatile String mode = MODE_CONNECTING;
    private int attempt;
    private int handshakeFailures;
    /** HTTP mode state; only the manager thread touches it. */
    private boolean probesEnabled;
    private long nextProbeAt;
    private boolean probeWantsProtocol2;

    TransportManager(Driver driver, Timings timings) {
        this.driver = driver;
        this.timings = timings;
        this.log = driver.log();
        this.thread = new Thread(this::run, "crafter-transport");
        this.thread.setDaemon(true);
    }

    void start() {
        thread.start();
    }

    String mode() {
        return mode;
    }

    void stop() {
        stop.set(true);
        WebSocketSession session = current;
        if (session != null) session.close();
        WebSocketSession probing = probe;
        if (probing != null) probing.close();
        wakeUp();
        thread.interrupt();
        if (Thread.currentThread() == thread) return;
        try {
            thread.join(5000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean stopped() {
        return stop.get() || driver.isRevoked() || Thread.currentThread().isInterrupted();
    }

    private void wakeUp() {
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    private void run() {
        try {
            WebSocketSession adopted = null;
            while (!stopped()) {
                WebSocketSession session;
                if (adopted != null) {
                    session = adopted;
                    adopted = null;
                } else {
                    mode = MODE_CONNECTING;
                    try {
                        session = driver.newSession();
                    } catch (RuntimeException invalidUrl) {
                        log.error("[CrafterConnect] Invalid WebSocket address (check api-url); using HTTP.");
                        runHttp(null);
                        return;
                    }
                    current = session;
                    session.open();
                }
                current = session;
                if (session.isWelcomed()) mode = MODE_WEBSOCKET;
                session.welcomed().thenRun(() -> mode = MODE_WEBSOCKET);
                WebSocketSession.End end = await(session);
                driver.sessionEnded(session);
                current = null;
                if (end == null || stopped()) return;

                if (end.welcomed()) {
                    handshakeFailures = 0;
                    if (end.uptimeMillis() >= timings.backoffResetUptime.toMillis()) attempt = 0;
                }
                ReconnectPolicy.Decision decision = ReconnectPolicy.afterClose(end.code(), end.reason(), end.welcomed(),
                        attempt + 1, timings);
                switch (decision.action()) {
                    case STOP -> {
                        driver.revokedByBackend();
                        return;
                    }
                    case PROTOCOL_2 -> {
                        log.warn("[CrafterConnect] Crafter does not support protocol 3 yet (" + end.reason()
                                + "); using protocol 2 and trying protocol 3 again in " + seconds(decision.delay()) + ".");
                        handshakeFailures = 0;
                        attempt = 0;
                        if (!runProtocol2(decision.delay())) return;
                    }
                    case RECONNECT -> {
                        if (decision.handshakeFailure()) handshakeFailures++;
                        if (handshakeFailures >= timings.handshakeFailuresBeforeFallback) {
                            log.warn("[CrafterConnect] WebSocket unavailable after " + handshakeFailures
                                    + " attempts (" + end.reason() + "); using HTTP long-poll and retrying the WebSocket every "
                                    + seconds(timings.probeInterval) + ".");
                            handshakeFailures = 0;
                            attempt = 0;
                            adopted = runHttp(timings.probeInterval);
                            if (adopted == null && probeWantsProtocol2 && !stopped()) {
                                probeWantsProtocol2 = false;
                                if (!runProtocol2(timings.legacyRetry)) return;
                                continue;
                            }
                            if (adopted == null) return;
                            continue;
                        }
                        attempt++;
                        logReconnect(end, decision.delay());
                        if (!sleep(decision.delay())) return;
                    }
                }
            }
        } finally {
            mode = MODE_STOPPED;
            current = null;
            WebSocketSession probing = probe;
            probe = null;
            if (probing != null) probing.close();
        }
    }

    private void logReconnect(WebSocketSession.End end, Duration delay) {
        int code = end.code();
        String wait = seconds(delay);
        switch (code) {
            case ReconnectPolicy.REPLACED -> log.warn("[CrafterConnect] Another connection with this server's token replaced "
                    + "this one (close 4009). Two servers may be using the same token; reconnecting in " + wait + ".");
            case ReconnectPolicy.STORE_UNAVAILABLE -> log.warn("[CrafterConnect] The store is unavailable (close 4003); retrying in " + wait + ".");
            case ReconnectPolicy.RATE_LIMITED -> log.warn("[CrafterConnect] Too many messages (close 4008); reconnecting in " + wait + ".");
            case ReconnectPolicy.TOO_MANY_SESSIONS -> log.warn("[CrafterConnect] Too many connections for this store (close 4013); reconnecting in " + wait + ".");
            case ReconnectPolicy.TOO_BIG -> log.warn("[CrafterConnect] Crafter closed the connection: a message was too big (close 1009); reconnecting in " + wait + ".");
            case ReconnectPolicy.PROTOCOL_ERROR -> log.warn("[CrafterConnect] Protocol error reported by Crafter (close 4000); reconnecting in " + wait + ".");
            default -> {
                if (end.welcomed()) {
                    log.warn("[CrafterConnect] Connection closed (code " + code + "); reconnecting in " + wait + ".");
                } else {
                    log.warn("[CrafterConnect] Connection failed (" + end.reason() + ", code " + code + "); retrying in " + wait + ".");
                }
            }
        }
    }

    /**
     * Protocol 2 mode: the protocol 2 WebSocket client runs (with its own reconnects) until {@code retry} passed, then
     * protocol 3 is tried again. False when stopping or the token was rejected.
     */
    private boolean runProtocol2(Duration retry) {
        mode = MODE_PROTOCOL_2;
        driver.startProtocol2();
        try {
            long deadline = System.nanoTime() + retry.toNanos();
            synchronized (wake) {
                while (!stopped()) {
                    if (driver.protocol2Revoked()) {
                        driver.revokedByBackend();
                        return false;
                    }
                    long left = deadline - System.nanoTime();
                    if (left <= 0) return true;
                    try {
                        wake.wait(Math.max(1, Math.min(1000, left / 1_000_000)));
                    } catch (InterruptedException interrupted) {
                        return false;
                    }
                }
            }
            return false;
        } finally {
            driver.stopProtocol2();
        }
    }

    /**
     * HTTP mode (sections 4.3-4.5): long-poll loop with a WebSocket probe every {@code probeDelay} (none when null).
     * Returns the welcomed probe session, or null when stopping (or when a probe found a protocol 2 backend). A probe
     * that reaches {@code welcome} during a long poll takes over only after that poll returned and its commands ran.
     */
    private WebSocketSession runHttp(Duration probeDelay) {
        mode = MODE_HTTP;
        driver.httpStarting();
        probesEnabled = probeDelay != null;
        nextProbeAt = probesEnabled ? System.nanoTime() + probeDelay.toNanos() : Long.MAX_VALUE;
        int failures = 0;
        try {
            while (!stopped()) {
                WebSocketSession ready = checkProbe();
                if (ready != null || stopped() || probeWantsProtocol2) return ready;
                maybeStartProbe();

                long delayMs = 0;
                long started = System.nanoTime();
                try {
                    int received = driver.httpCycle(timings.longPollWaitSeconds);
                    failures = 0;
                    boolean quick = System.nanoTime() - started < timings.quickPoll.toNanos();
                    if (received == 0 && quick) delayMs = timings.idlePollDelay.toMillis();
                } catch (HttpApi.TokenRevokedException tokenRevoked) {
                    driver.revokedByBackend();
                    return null;
                } catch (HttpApi.UnreachableException unreachable) {
                    failures++;
                    delayMs = timings.httpErrorDelay(failures).toMillis();
                    log.warn("[CrafterConnect] Crafter unreachable over HTTP (" + unreachable.getMessage() + "); retrying in "
                            + seconds(Duration.ofMillis(delayMs)) + ".");
                } catch (RuntimeException error) {
                    log.error("[CrafterConnect] Delivery cycle failed: " + error.getClass().getSimpleName());
                    delayMs = timings.idlePollDelay.toMillis();
                }

                ready = checkProbe();
                if (ready != null || stopped() || probeWantsProtocol2) return ready;
                if (delayMs > 0 && !sleepInHttpMode(delayMs)) return null;
            }
            return null;
        } finally {
            probesEnabled = false;
            driver.httpStopped();
        }
    }

    /** The probe reached welcome (returned), failed (next probe scheduled; 4001 revokes) or is still running (null). */
    private WebSocketSession checkProbe() {
        WebSocketSession probing = probe;
        if (probing == null) return null;
        if (probing.isWelcomed()) {
            probe = null;
            log.info("[CrafterConnect] WebSocket is back; leaving HTTP mode.");
            return probing;
        }
        if (!probing.ended().isDone()) return null;
        probe = null;
        WebSocketSession.End end = probing.ended().getNow(null);
        int code = end == null ? ReconnectPolicy.ABNORMAL : end.code();
        ReconnectPolicy.Decision decision = ReconnectPolicy.afterClose(code, end == null ? null : end.reason(), false, 1, timings);
        if (decision.action() == ReconnectPolicy.Action.STOP) {
            driver.revokedByBackend();
            return null;
        }
        if (decision.action() == ReconnectPolicy.Action.PROTOCOL_2) {
            // The WebSocket works but the backend only speaks protocol 2: better than HTTP
            log.warn("[CrafterConnect] WebSocket reachable but Crafter does not support protocol 3 yet; using protocol 2.");
            probeWantsProtocol2 = true;
            return null;
        }
        nextProbeAt = System.nanoTime() + timings.probeInterval.toNanos();
        log.debug("[CrafterConnect] WebSocket probe failed (code " + code + "); next try in " + seconds(timings.probeInterval) + ".");
        return null;
    }

    private void maybeStartProbe() {
        if (probesEnabled && probe == null && System.nanoTime() - nextProbeAt >= 0) startProbe();
    }

    private void startProbe() {
        WebSocketSession session;
        try {
            session = driver.newSession();
        } catch (RuntimeException invalidUrl) {
            return;
        }
        probe = session;
        session.welcomed().whenComplete((welcome, error) -> wakeUp());
        session.ended().whenComplete((end, error) -> wakeUp());
        session.open();
    }

    /** Waits until the session ends; null when stopping. */
    private WebSocketSession.End await(WebSocketSession session) {
        try {
            return session.ended().get();
        } catch (InterruptedException interrupted) {
            session.close();
            return null;
        } catch (ExecutionException impossible) {
            return new WebSocketSession.End(ReconnectPolicy.ABNORMAL, "failed", false, 0);
        }
    }

    private boolean sleep(Duration delay) {
        long deadline = System.nanoTime() + delay.toNanos();
        synchronized (wake) {
            while (!stopped()) {
                long left = deadline - System.nanoTime();
                if (left <= 0) return true;
                try {
                    wake.wait(Math.max(1, left / 1_000_000));
                } catch (InterruptedException interrupted) {
                    return false;
                }
            }
        }
        return false;
    }

    /** Sleeps between HTTP polls; starts a due probe and wakes early when it reached {@code welcome} or ended. */
    private boolean sleepInHttpMode(long delayMs) {
        long deadline = System.nanoTime() + delayMs * 1_000_000;
        while (!stopped()) {
            maybeStartProbe();
            WebSocketSession probing = probe;
            if (probing != null && (probing.isWelcomed() || probing.ended().isDone())) return true;
            long left = deadline - System.nanoTime();
            if (left <= 0) return true;
            long waitMs = Math.max(1, Math.min(left / 1_000_000, 100));
            if (probesEnabled && probe == null) {
                waitMs = Math.max(1, Math.min(waitMs, (nextProbeAt - System.nanoTime()) / 1_000_000));
            }
            synchronized (wake) {
                try {
                    wake.wait(waitMs);
                } catch (InterruptedException interrupted) {
                    return false;
                }
            }
        }
        return false;
    }

    static String seconds(Duration duration) {
        long ms = duration.toMillis();
        if (ms >= 60_000 && ms % 60_000 == 0) return (ms / 60_000) + " min";
        if (ms >= 1000) return (ms / 1000) + "s";
        return ms + "ms";
    }
}
