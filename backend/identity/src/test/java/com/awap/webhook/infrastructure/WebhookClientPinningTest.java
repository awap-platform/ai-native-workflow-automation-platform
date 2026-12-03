package com.awap.webhook.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import com.awap.webhook.application.WebhookAttemptResult;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * DNS-rebinding, redirect and userinfo tests proving that the webhook client connects only to the
 * address the SSRF guard validated, while keeping the original hostname for Host/SNI.
 */
class WebhookClientPinningTest {

  private HttpServer server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
  }

  private static OkHttpClient base() {
    return new OkHttpClient.Builder().build();
  }

  private static WebhookClient client(OkHttpClient base, SsrfGuard.Resolver resolver) {
    return new WebhookClient(
        new WebhookSigner(),
        new SsrfGuard("webhook.test", resolver),
        new OutboundAllowlist("webhook.test"),
        "s3cret",
        base);
  }

  private static SsrfGuard.Resolver pinnedToLoopback() {
    return host -> new InetAddress[] {InetAddress.getByName("127.0.0.1")};
  }

  @Test
  void connectsToThePinnedAddressAndKeepsTheOriginalHostHeader() throws Exception {
    AtomicReference<String> hostHeader = new AtomicReference<>();
    AtomicInteger lookups = new AtomicInteger();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/hook",
        exchange -> {
          hostHeader.set(exchange.getRequestHeaders().getFirst("Host"));
          byte[] body = exchange.getRequestBody().readAllBytes();
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    int port = server.getAddress().getPort();

    AtomicReference<InetSocketAddress> connected = new AtomicReference<>();
    OkHttpClient base =
        new OkHttpClient.Builder()
            .eventListener(
                new EventListener() {
                  @Override
                  public void connectStart(
                      Call call, InetSocketAddress inetSocketAddress, Proxy proxy) {
                    connected.set(inetSocketAddress);
                  }
                })
            .build();
    WebhookClient webhookClient =
        client(
            base,
            host -> {
              lookups.incrementAndGet();
              return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
            });

    WebhookAttemptResult result =
        webhookClient.attempt(
            "http://webhook.test:" + port + "/hook", "{}", "key-1", Duration.ofSeconds(2));

    assertThat(result.success()).isTrue();
    assertThat(lookups).hasValue(1);
    assertThat(connected.get().getAddress()).isEqualTo(InetAddress.getByName("127.0.0.1"));
    assertThat(connected.get().getPort()).isEqualTo(port);
    assertThat(hostHeader.get()).isEqualTo("webhook.test:" + port);
  }

  @Test
  void neverFollowsARedirect() throws Exception {
    AtomicInteger internalHits = new AtomicInteger();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    int port = server.getAddress().getPort();
    server.createContext(
        "/hook",
        exchange -> {
          exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/internal");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });
    server.createContext(
        "/internal",
        exchange -> {
          internalHits.incrementAndGet();
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
    WebhookClient webhookClient = client(base(), pinnedToLoopback());

    WebhookAttemptResult result =
        webhookClient.attempt(
            "http://webhook.test:" + port + "/hook", "{}", "key-1", Duration.ofSeconds(2));

    assertThat(result.statusCode()).isEqualTo(302);
    assertThat(result.success()).isFalse();
    assertThat(internalHits).hasValue(0);
  }

  @Test
  void postTreatsARedirectStatusAsAFailure() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    int port = server.getAddress().getPort();
    server.createContext(
        "/hook",
        exchange -> {
          exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/internal");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });
    server.start();
    WebhookClient webhookClient = client(base(), pinnedToLoopback());

    assertThatThrownBy(() -> webhookClient.post("http://webhook.test:" + port + "/hook", "{}"))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("status 302");
  }

  @Test
  void aSecondDnsAnswerIsNeverUsed() throws Exception {
    AtomicInteger lookups = new AtomicInteger();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/hook",
        exchange -> {
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
    int port = server.getAddress().getPort();
    WebhookClient webhookClient =
        client(
            base(),
            host ->
                new InetAddress[] {
                  InetAddress.getByName(
                      lookups.incrementAndGet() == 1 ? "127.0.0.1" : "169.254.169.254")
                });

    WebhookAttemptResult result =
        webhookClient.attempt(
            "http://webhook.test:" + port + "/hook", "{}", "key-1", Duration.ofSeconds(2));

    assertThat(result.success()).isTrue();
    assertThat(lookups).hasValue(1);
  }

  @Test
  void aUserinfoTrickCannotBypassTheAllowlist() {
    WebhookClient webhookClient =
        new WebhookClient(
            new WebhookSigner(),
            new SsrfGuard("", host -> new InetAddress[] {InetAddress.getByName("93.184.216.34")}),
            new OutboundAllowlist("allowed.example"),
            "s3cret",
            new OkHttpClient());

    assertThatThrownBy(
            () ->
                webhookClient.attempt(
                    "http://allowed.example@evil.example/hook", "{}", "key", Duration.ofSeconds(1)))
        .isInstanceOf(AwapException.class);
  }
}
