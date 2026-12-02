package net.crafter.plugin.core.connect;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** HTTP request (tests use a fake implementation; no real network access) */
public interface HttpTransport {

    Duration DEFAULT_TIMEOUT = Duration.ofSeconds(20);

    record Response(int status, String body) {}

    Response send(String method, URI uri, Map<String, String> headers, String jsonBody) throws IOException;

    /** Same as {@link #send(String, URI, Map, String)} with a request timeout (long polls need more than 20 s) */
    default Response send(String method, URI uri, Map<String, String> headers, String jsonBody, Duration timeout)
            throws IOException {
        return send(method, uri, headers, jsonBody);
    }

    /** Default implementation using java.net.http */
    static HttpTransport standard(String userAgent) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new HttpTransport() {
            @Override
            public Response send(String method, URI uri, Map<String, String> headers, String body) throws IOException {
                return send(method, uri, headers, body, DEFAULT_TIMEOUT);
            }

            @Override
            public Response send(String method, URI uri, Map<String, String> headers, String body, Duration timeout)
                    throws IOException {
                HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                        .timeout(timeout == null ? DEFAULT_TIMEOUT : timeout)
                        .header("Accept", "application/json")
                        .header("User-Agent", userAgent);
                headers.forEach(b::header);
                if (body != null) {
                    b.header("Content-Type", "application/json");
                    b.method(method, HttpRequest.BodyPublishers.ofString(body));
                } else {
                    b.method(method, HttpRequest.BodyPublishers.noBody());
                }
                try {
                    HttpResponse<String> res = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
                    return new Response(res.statusCode(), res.body());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                }
            }
        };
    }
}
