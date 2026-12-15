package com.awap.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OidcTokenClientTest {

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final AtomicReference<String> lastBody = new AtomicReference<>();
  private final AtomicReference<String> lastContentType = new AtomicReference<>();
  private volatile int status = 200;
  private volatile String responseBody = "{\"id_token\":\"header.payload.signature\"}";
  private HttpServer server;

  @BeforeEach
  void startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/token",
        exchange -> {
          lastBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          lastContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
          byte[] payload = responseBody.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status, payload.length);
          exchange.getResponseBody().write(payload);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  private String endpoint() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/token";
  }

  @Test
  void exchangesTheAuthorizationCodeWithPkceAndReturnsTheIdToken() {
    OidcTokenClient client = new OidcTokenClient(objectMapper, HttpClient.newHttpClient());

    String token =
        client.exchangeCode(
            endpoint(), "client-1", "secret-1", "code-1", "https://app/cb", "verifier-1");

    assertThat(token).isEqualTo("header.payload.signature");
    assertThat(lastContentType.get()).startsWith("application/x-www-form-urlencoded");
    assertThat(lastBody.get())
        .contains("grant_type=authorization_code")
        .contains("code=code-1")
        .contains("redirect_uri=https%3A%2F%2Fapp%2Fcb")
        .contains("client_id=client-1")
        .contains("client_secret=secret-1")
        .contains("code_verifier=verifier-1");
  }

  @Test
  void nonSuccessStatusIsReportedAsProviderUnavailableWithoutLeakingTheSecret() {
    status = 401;
    responseBody = "{\"error\":\"invalid_client\"}";
    OidcTokenClient client = new OidcTokenClient(objectMapper, HttpClient.newHttpClient());

    assertThatThrownBy(
            () ->
                client.exchangeCode(
                    endpoint(), "id", "super-secret", "code", "https://app/cb", "v"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(com.awap.common.api.ErrorCode.SSO_IDP_UNAVAILABLE))
        .hasMessageNotContaining("super-secret");
  }

  @Test
  void missingIdTokenOrMalformedJsonAreRejected() {
    responseBody = "{\"access_token\":\"only-access\"}";
    OidcTokenClient client = new OidcTokenClient(objectMapper, HttpClient.newHttpClient());
    assertThatThrownBy(
            () -> client.exchangeCode(endpoint(), "id", "secret", "code", "https://app/cb", "v"))
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(com.awap.common.api.ErrorCode.SSO_TOKEN_INVALID));

    responseBody = "not-json";
    assertThatThrownBy(
            () -> client.exchangeCode(endpoint(), "id", "secret", "code", "https://app/cb", "v"))
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(com.awap.common.api.ErrorCode.SSO_IDP_UNAVAILABLE));
  }

  @Test
  void anInvalidEndpointIsAMisconfiguration() {
    OidcTokenClient client = new OidcTokenClient(objectMapper, HttpClient.newHttpClient());
    assertThatThrownBy(
            () -> client.exchangeCode("http://[bad", "id", "secret", "code", "https://app/cb", "v"))
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(com.awap.common.api.ErrorCode.SSO_PROVIDER_MISCONFIGURED));
  }

  @Test
  void ioAndInterruptedFailuresAreReportedAsUnavailable() throws Exception {
    String endpoint = endpoint();
    server.stop(0);
    OidcTokenClient client = new OidcTokenClient(objectMapper, HttpClient.newHttpClient());
    assertThatThrownBy(
            () -> client.exchangeCode(endpoint, "id", "secret", "code", "https://app/cb", "v"))
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(com.awap.common.api.ErrorCode.SSO_IDP_UNAVAILABLE));

    HttpClient mockClient = mock(HttpClient.class);
    when(mockClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenThrow(new InterruptedException("stop"));
    OidcTokenClient interruptedClient = new OidcTokenClient(objectMapper, mockClient);
    assertThatThrownBy(
            () ->
                interruptedClient.exchangeCode(
                    "https://idp.test/token", "id", "secret", "code", "https://app/cb", "v"))
        .satisfies(
            ex ->
                assertThat(((AwapException) ex).errorCode())
                    .isEqualTo(com.awap.common.api.ErrorCode.SSO_IDP_UNAVAILABLE));
    assertThat(Thread.interrupted()).isTrue();
  }
}
