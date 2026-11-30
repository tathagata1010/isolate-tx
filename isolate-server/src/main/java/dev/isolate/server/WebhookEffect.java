package dev.isolate.server;

import dev.isolate.saga.EffectHandler;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Delivers an irreversible effect after commit by POSTing it to a configured URL.
 *
 * <p>The engine's outbox calls {@link #deliver} only after the transaction committed, and keeps calling
 * it (with backoff, across restarts) until it returns normally. So: any 2xx means delivered; anything
 * else throws and is retried. The {@code Idempotency-Key} header stays the same on every retry, which
 * lets the receiver turn at-least-once delivery into effectively-once.
 */
final class WebhookEffect implements EffectHandler {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final String name;
    private final URI url;
    private final byte[] secret;      // null: unsigned
    private final HttpClient http;

    WebhookEffect(String name, URI url, String secret, HttpClient http) {
        this.name = name;
        this.url = url;
        this.secret = secret == null ? null : secret.getBytes(StandardCharsets.UTF_8);
        this.http = http;
    }

    @Override
    public void deliver(String idempotencyKey, String payload) throws IOException, InterruptedException {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("effect", name);
        envelope.put("idempotencyKey", idempotencyKey);
        envelope.put("txId", idempotencyKey.substring(0, Math.max(0, idempotencyKey.indexOf(':'))));
        envelope.put("payload", payload);
        String body = Json.write(envelope);

        HttpRequest.Builder request = HttpRequest.newBuilder(url)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .header("X-Isolate-Effect", name)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (secret != null) {
            request.header("X-Isolate-Signature", "sha256=" + sign(secret, body));
        }
        HttpResponse<Void> response = http.send(request.build(), HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("effect '" + name + "' got HTTP " + response.statusCode() + " from " + url);
        }
    }

    /** HMAC-SHA256 of the body, hex encoded: what receivers recompute to verify a call. */
    static String sign(byte[] secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }
}
