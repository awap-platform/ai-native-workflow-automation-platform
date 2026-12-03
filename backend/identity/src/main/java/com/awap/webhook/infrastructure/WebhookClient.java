package com.awap.webhook.infrastructure;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.webhook.application.WebhookAttemptResult;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Sends HMAC-signed outbound webhook requests with SSRF and allowlist enforcement.
 *
 * <p>The SSRF guard resolves the target once and returns the validated address. The HTTP client is
 * then given a custom {@link Dns} that can only return that address, while the request keeps the
 * original hostname, so the {@code Host} header and the TLS SNI (and therefore certificate
 * verification) still use the configured receiver name. Redirects are never followed: a {@code 3xx}
 * is reported as a delivery failure instead of being followed to a different host.
 */
@Component
public class WebhookClient {

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
  private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
  private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

  private final WebhookSigner signer;
  private final SsrfGuard ssrfGuard;
  private final OutboundAllowlist allowlist;
  private final String secret;
  private final OkHttpClient httpClient;

  @Autowired
  public WebhookClient(
      WebhookSigner signer,
      SsrfGuard ssrfGuard,
      OutboundAllowlist allowlist,
      @Value("${awap.webhook.secret:}") String secret) {
    this(signer, ssrfGuard, allowlist, secret, defaultClient());
  }

  WebhookClient(
      WebhookSigner signer,
      SsrfGuard ssrfGuard,
      OutboundAllowlist allowlist,
      String secret,
      OkHttpClient httpClient) {
    this.signer = signer;
    this.ssrfGuard = ssrfGuard;
    this.allowlist = allowlist;
    this.secret = secret;
    this.httpClient = httpClient;
  }

  private static OkHttpClient defaultClient() {
    return new OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build();
  }

  /** Posts the payload and returns the response body. Throws on non-2xx or transport failure. */
  public String post(String url, String payload) {
    return post(url, payload, null, READ_TIMEOUT);
  }

  /**
   * Posts the payload with a stable idempotency key and a per-call timeout. The key lets external
   * receivers de-duplicate retries triggered by node-level recovery.
   */
  public String post(String url, String payload, String idempotencyKey, Duration timeout) {
    WebhookAttemptResult result = attempt(url, payload, idempotencyKey, timeout);
    if (result.transportFailure()) {
      throw new AwapException(
          ErrorCode.GENERIC_INTERNAL_ERROR,
          HttpStatus.BAD_GATEWAY,
          "Webhook request failed: " + result.error().orElse("unknown transport error"));
    }
    if (result.statusCode() >= 300) {
      throw new AwapException(
          ErrorCode.GENERIC_INTERNAL_ERROR,
          HttpStatus.BAD_GATEWAY,
          "Webhook target returned status " + result.statusCode() + ".");
    }
    return result.body();
  }

  /**
   * Performs exactly one signed request and reports the outcome instead of throwing for HTTP error
   * statuses, so the retry policy can classify them. The SSRF guard, the outbound allowlist and the
   * HMAC signature are re-applied on every call (i.e. on every retry), and the connection is pinned
   * to the address the guard validated on this call.
   */
  public WebhookAttemptResult attempt(
      String url, String payload, String idempotencyKey, Duration timeout) {
    SsrfGuard.ResolvedTarget target = ssrfGuard.resolveAndValidate(url);
    allowlist.assertAllowed(url);
    long timestamp = System.currentTimeMillis();
    String signature = signer.sign(secret, payload, timestamp);

    Request.Builder requestBuilder =
        new Request.Builder()
            .url(url)
            .header("X-Awap-Signature", signature)
            .header("X-Awap-Timestamp", String.valueOf(timestamp))
            .post(RequestBody.create(payload, JSON));
    if (idempotencyKey != null && !idempotencyKey.isBlank()) {
      requestBuilder.header("Idempotency-Key", idempotencyKey);
    }

    OkHttpClient pinnedClient =
        httpClient
            .newBuilder()
            .dns(pinnedDns(target))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(timeout == null ? READ_TIMEOUT : timeout)
            .build();

    try (Response response = pinnedClient.newCall(requestBuilder.build()).execute()) {
      int status = response.code();
      String responseBody = response.body().string();
      if (status >= 300) {
        return WebhookAttemptResult.httpError(status, responseBody, response.header("Retry-After"));
      }
      return WebhookAttemptResult.success(status, responseBody);
    } catch (IOException ex) {
      return WebhookAttemptResult.transportFailure(
          "Webhook request failed: " + ex.getClass().getSimpleName());
    }
  }

  /**
   * A DNS stub that can only ever return the address validated for this attempt. Because the
   * request keeps the original URL hostname, OkHttp still uses that hostname for the {@code Host}
   * header and for TLS SNI; it can never resolve the host to a different address.
   */
  private static Dns pinnedDns(SsrfGuard.ResolvedTarget target) {
    return ignored -> List.of(target.address());
  }
}
