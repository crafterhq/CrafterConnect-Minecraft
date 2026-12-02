package net.crafter.plugin.core.transport;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Transport timers (backend docs/architecture/game-connectors.md sections 9.1, 9.11, 9.12). The defaults are the
 * protocol values; tests shorten them. Heartbeat interval and timeout come from {@code welcome}, not from here.
 */
public final class Timings {
    /** TCP + TLS + upgrade. */
    Duration connectTimeout = Duration.ofSeconds(10);
    /** From the upgrade to {@code welcome}. */
    Duration welcomeTimeout = Duration.ofSeconds(10);
    /** Backoff before attempt n: min(max, base x 2^(n-1)) x jitter. */
    Duration backoffBase = Duration.ofSeconds(1);
    Duration backoffMax = Duration.ofSeconds(60);
    /** A session that stayed up this long resets the backoff. */
    Duration backoffResetUptime = Duration.ofSeconds(60);
    /** Close 4003: store unavailable. */
    Duration storeUnavailableDelay = Duration.ofMinutes(5);
    /** Close 4008: rate limit exceeded repeatedly (minimum). */
    Duration rateLimitedDelay = Duration.ofSeconds(30);
    /** Close 4009: replaced by a newer session (minimum). */
    Duration replacedDelay = Duration.ofSeconds(60);
    /** Close 4013: too many sessions for the store (minimum). */
    Duration tooManySessionsDelay = Duration.ofSeconds(60);
    /** Close 4029: reconnected too fast (minimum). */
    Duration conflictDelay = Duration.ofSeconds(5);
    /** HTTP mode: try the WebSocket again this often. */
    Duration probeInterval = Duration.ofMinutes(5);
    /** Protocol 2 mode (close 4004 or a backend without protocol 3): try protocol 3 again after this. */
    Duration legacyRetry = Duration.ofMinutes(30);
    /** Failed handshakes in a row before HTTP fallback. */
    int handshakeFailuresBeforeFallback = 3;
    /** Acks ready within this window go in one {@code ack} message. */
    Duration ackBatchDelay = Duration.ofMillis(250);
    /** HTTP mode long poll ({@code wait}, 0-25 s). */
    int longPollWaitSeconds = HttpApi.MAX_WAIT_SECONDS;
    /** HTTP mode: heartbeat event interval. */
    Duration httpHeartbeat = Duration.ofSeconds(30);
    /** HTTP mode: an empty poll answered faster than this means the backend did not hold it. */
    Duration quickPoll = Duration.ofSeconds(1);
    /** HTTP mode pause after a quick empty poll. */
    Duration idlePollDelay = Duration.ofSeconds(10);
    /** HTTP mode pause after an error, doubled up to {@link #httpErrorMax}. */
    Duration httpErrorBase = Duration.ofSeconds(5);
    Duration httpErrorMax = Duration.ofMinutes(5);
    /** Store statistics (PlaceholderAPI) refresh interval. */
    Duration statisticsRefresh = Duration.ofMinutes(15);
    /** Random factor in [0.5, 1.0]. */
    DoubleSupplier jitter = () -> 0.5 + ThreadLocalRandom.current().nextDouble() * 0.5;

    public static Timings defaults() {
        return new Timings();
    }

    /** Delay before reconnect attempt {@code attempt} (1-based), jitter included. */
    Duration backoff(int attempt) {
        int n = Math.max(1, attempt);
        long base = backoffBase.toMillis();
        long max = backoffMax.toMillis();
        long raw = n > 30 ? max : Math.min(max, base * (1L << (n - 1)));
        double factor = Math.max(0.5, Math.min(1.0, jitter.getAsDouble()));
        return Duration.ofMillis(Math.round(raw * factor));
    }

    /** HTTP error backoff after {@code failures} failures in a row (1-based). */
    Duration httpErrorDelay(int failures) {
        int n = Math.max(1, Math.min(failures, 20));
        long raw = httpErrorBase.toMillis() * (1L << (n - 1));
        return Duration.ofMillis(Math.min(raw, httpErrorMax.toMillis()));
    }
}
