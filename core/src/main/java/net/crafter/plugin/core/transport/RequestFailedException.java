package net.crafter.plugin.core.transport;

/** A protocol 3 request failed (section 9.9 error codes); the message is a short code, never player data. */
public final class RequestFailedException extends RuntimeException {
    public static final String NOT_CONNECTED = "not_connected";
    public static final String BUSY = "busy";
    public static final String TIMEOUT = "timeout";
    public static final String FAILED = "failed";
    public static final String UNKNOWN_METHOD = "unknown_method";
    public static final String INVALID_PARAMS = "invalid_params";
    public static final String CAPABILITY_MISSING = "capability_missing";

    private final String code;

    public RequestFailedException(String code, String message) {
        super(message == null ? code : message, null, false, false);
        this.code = code == null ? FAILED : code;
    }

    public String code() {
        return code;
    }
}
