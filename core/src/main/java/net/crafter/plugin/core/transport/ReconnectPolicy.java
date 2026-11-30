package net.crafter.plugin.core.transport;

import java.time.Duration;
import java.util.Locale;

/**
 * What the plugin does after a protocol 3 WebSocket session ends (backend docs/architecture/game-connectors.md
 * sections 9.11 and 9.12). Pure: the transport manager applies the decision.
 *
 * <p>Minecraft difference: close {@code 4004} (or a backend that answers in protocol 2) switches to the protocol 2
 * WebSocket instead of HTTP, so the plugin keeps working against backends without protocol 3.</p>
 */
public final class ReconnectPolicy {
    public static final int NORMAL = 1000;
    public static final int GOING_AWAY = 1001;
    /** Abnormal close (network); also used locally for failed connects and dead sockets. */
    public static final int ABNORMAL = 1006;
    /** Policy violation: protocol 2 backends close revoked tokens with 1008 "Invalid server token". */
    public static final int POLICY = 1008;
    public static final int TOO_BIG = 1009;
    public static final int INTERNAL_ERROR = 1011;
    public static final int PROTOCOL_ERROR = 4000;
    public static final int TOKEN_INVALID = 4001;
    public static final int HELLO_TIMEOUT = 4002;
    public static final int STORE_UNAVAILABLE = 4003;
    public static final int PROTOCOL_UNSUPPORTED = 4004;
    public static final int RATE_LIMITED = 4008;
    public static final int REPLACED = 4009;
    public static final int HEARTBEAT_TIMEOUT = 4010;
    public static final int TOO_MANY_SESSIONS = 4013;
    public static final int CONFLICT = 4029;

    public enum Action {
        /** Reconnect the WebSocket after {@link Decision#delay()}. */
        RECONNECT,
        /** Token revoked: no WebSocket, no HTTP until the connect command runs again. */
        STOP,
        /** The backend does not speak protocol 3: use protocol 2; try protocol 3 again after {@link Decision#delay()}. */
        PROTOCOL_2
    }

    /**
     * @param action           what to do
     * @param delay            wait before the next attempt (backoff, close-code minimum, or the protocol 3 retry time)
     * @param handshakeFailure whether this counts toward the HTTP fallback (a failed attempt that never reached
     *                         {@code welcome} for a transport reason)
     */
    public record Decision(Action action, Duration delay, boolean handshakeFailure) {
    }

    private ReconnectPolicy() {
    }

    public static Decision afterClose(int code, boolean welcomed, int attempt, Timings timings) {
        return afterClose(code, null, welcomed, attempt, timings);
    }

    /**
     * Decision for a session that ended with {@code code}.
     *
     * @param reason   close reason (only used for the protocol 2 style {@code 1008} token revocation)
     * @param welcomed whether the session reached {@code welcome}
     * @param attempt  reconnect attempt number this delay is for (1-based; the caller resets it after a long session)
     */
    public static Decision afterClose(int code, String reason, boolean welcomed, int attempt, Timings timings) {
        Duration backoff = timings.backoff(attempt);
        if (code == POLICY && reason != null && reason.toLowerCase(Locale.ROOT).contains("token")) {
            return new Decision(Action.STOP, Duration.ZERO, false);
        }
        return switch (code) {
            case TOKEN_INVALID -> new Decision(Action.STOP, Duration.ZERO, false);
            case PROTOCOL_UNSUPPORTED -> new Decision(Action.PROTOCOL_2, timings.legacyRetry, false);
            // No HTTP fallback: it fails the same way
            case STORE_UNAVAILABLE -> new Decision(Action.RECONNECT, timings.storeUnavailableDelay, false);
            case RATE_LIMITED -> new Decision(Action.RECONNECT, max(backoff, timings.rateLimitedDelay), false);
            case REPLACED -> new Decision(Action.RECONNECT, max(backoff, timings.replacedDelay), false);
            case TOO_MANY_SESSIONS -> new Decision(Action.RECONNECT, max(backoff, timings.tooManySessionsDelay), false);
            case CONFLICT -> new Decision(Action.RECONNECT, max(backoff, timings.conflictDelay), false);
            // 1000, 1001, 1006, 1009, 1011, 4000, 4002, 4010 and unknown codes: backoff. Only a session that never got
            // a welcome counts toward the fallback (refused, timeout, non-101 upgrade, TLS error, proxy).
            default -> new Decision(Action.RECONNECT, backoff, !welcomed);
        };
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }
}
