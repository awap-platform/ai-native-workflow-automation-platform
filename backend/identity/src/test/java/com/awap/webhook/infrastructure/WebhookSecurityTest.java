package com.awap.webhook.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Tests HMAC signing, SSRF protection, outbound allowlisting and the HTTP client round-trip. */
class WebhookSecurityTest {

  private HttpServer server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void signerIsDeterministicAndVariesWithPayload() {
    WebhookSigner signer = new WebhookSigner();
    String first = signer.sign("secret", "payload", 123L);
    String second = signer.sign("secret", "payload", 123L);
    String different = signer.sign("secret", "other", 123L);

    assertThat(first).isEqualTo(second);
    assertThat(first).isNotEqualTo(different);
    assertThat(first).matches("^[0-9a-f]{64}$");
  }

  @Test
  void ssrfGuardBlocksLoopback() {
    SsrfGuard guard = new SsrfGuard("");
    assertThatThrownBy(() -> guard.assertSafe("http://127.0.0.1/hook"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://localhost/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void ssrfGuardBlocksPrivateRanges() {
    SsrfGuard guard = new SsrfGuard("");
    assertThatThrownBy(() -> guard.assertSafe("http://10.0.0.5/hook"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://192.168.1.10/hook"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://169.254.169.254/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void ssrfGuardAllowsOnlyTheExplicitlyTrustedHost() {
    // The opt-in exists for receivers that legitimately live on a private network (and for the
    // local Compose fake webhook); it must not widen to any other loopback/private target.
    SsrfGuard guard = new SsrfGuard(" fake-webhook , Internal.Example ");
    guard.assertSafe("http://fake-webhook:9099/webhook");
    guard.assertSafe("http://internal.example/hook");

    assertThatThrownBy(() -> guard.assertSafe("http://127.0.0.1/hook"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://10.0.0.5/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void ssrfGuardBlocksIpv4MappedIpv6() {
    SsrfGuard guard = new SsrfGuard("");
    assertThatThrownBy(() -> guard.assertSafe("http://[::ffff:127.0.0.1]/hook"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://[::ffff:10.0.0.5]/hook"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> guard.assertSafe("http://[::ffff:169.254.169.254]/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void allowlistAllowsConfiguredHost() {
    OutboundAllowlist allowlist = new OutboundAllowlist("example.com");
    allowlist.assertAllowed("https://example.com/hook");
  }

  @Test
  void allowlistRejectsUnconfiguredHost() {
    OutboundAllowlist allowlist = new OutboundAllowlist("example.com");
    assertThatThrownBy(() -> allowlist.assertAllowed("https://evil.example.net/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void allowlistDeniesAllWhenEmpty() {
    OutboundAllowlist allowlist = new OutboundAllowlist("");
    assertThatThrownBy(() -> allowlist.assertAllowed("https://example.com/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void webhookClientSignsAndPosts() throws Exception {
    AtomicReference<String> capturedSignature = new AtomicReference<>();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/hook",
        exchange -> {
          capturedSignature.set(exchange.getRequestHeaders().getFirst("X-Awap-Signature"));
          byte[] body = exchange.getRequestBody().readAllBytes();
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();

    WebhookSigner signer = new WebhookSigner();
    WebhookClient client =
        new WebhookClient(
            signer,
            new SsrfGuard("127.0.0.1"),
            new OutboundAllowlist("127.0.0.1"),
            "s3cret",
            new OkHttpClient());

    String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    String response = client.post(url, "hello");

    assertThat(response).isEqualTo("hello");
    assertThat(capturedSignature.get()).matches("^[0-9a-f]{64}$");
  }

  @Test
  void aTrustedLoopbackHostReachesTheReceiverThroughTheRealGuardAndAllowlist() throws Exception {
    AtomicReference<String> capturedSignature = new AtomicReference<>();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/hook",
        exchange -> {
          capturedSignature.set(exchange.getRequestHeaders().getFirst("X-Awap-Signature"));
          byte[] body = exchange.getRequestBody().readAllBytes();
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();

    // Same wiring the local Compose stack uses: only the explicitly trusted host is exempt from
    // the private-range block, and the allowlist still has to contain it.
    WebhookClient client =
        new WebhookClient(
            new WebhookSigner(),
            new SsrfGuard("127.0.0.1"),
            new OutboundAllowlist("127.0.0.1"),
            "s3cret",
            new OkHttpClient());

    String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    String response = client.post(url, "hello");

    assertThat(response).isEqualTo("hello");
    assertThat(capturedSignature.get()).matches("^[0-9a-f]{64}$");
  }

  @Test
  void theSpringConstructorBuildsADefaultClient() {
    WebhookClient client =
        new WebhookClient(
            new WebhookSigner(), new SsrfGuard(""), new OutboundAllowlist(""), "s3cret");

    assertThat(client).isNotNull();
  }
}
