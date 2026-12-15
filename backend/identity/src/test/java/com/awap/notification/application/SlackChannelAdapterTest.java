package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.notification.domain.NotificationChannel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Wire-level tests for the Slack incoming-webhook transport. */
class SlackChannelAdapterTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final String WEBHOOK = "https://hooks.slack.com/services/T000/B000/XXXX";

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final HttpClient client = mock(HttpClient.class);
  private final HttpResponse<String> response = mockResponse();

  private static HttpResponse<String> mockResponse() {
    @SuppressWarnings("unchecked")
    HttpResponse<String> response = mock(HttpResponse.class);
    return response;
  }

  @BeforeEach
  void setUp() throws Exception {
    when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenReturn(response);
  }

  private SlackChannelAdapter adapter(boolean enabled) {
    NotificationProviderProperties.Slack settings = new NotificationProviderProperties.Slack();
    settings.setEnabled(enabled);
    settings.setTimeoutMs(2_000L);
    return new SlackChannelAdapter(settings, objectMapper, client);
  }

  private static NotificationMessage message() {
    return NotificationMessage.of(TENANT, WEBHOOK, NotificationChannel.SLACK, "Subject", "Body");
  }

  @Test
  void disabledTransportLogsOnlyAndNeverCallsSlack() throws Exception {
    assertThat(adapter(false).dispatch(message())).isNull();
    verify(client, never()).send(any(), any());
  }

  @Test
  void postsTheSlackTextPayloadAndReturnsTheMessageTs() throws Exception {
    when(response.statusCode()).thenReturn(200);
    when(response.body()).thenReturn("{\"ok\":true,\"ts\":\"1700000000.000100\"}");

    String id = adapter(true).dispatch(message());

    assertThat(id).isEqualTo("1700000000.000100");
    ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
    verify(client).send(request.capture(), any());
    assertThat(request.getValue().uri().toString()).isEqualTo(WEBHOOK);
    assertThat(request.getValue().headers().firstValue("Content-Type"))
        .contains("application/json");
    assertThat(request.getValue().headers().firstValue("Authorization")).isEmpty();
    JsonNode payload = objectMapper.readTree(body(request.getValue()));
    assertThat(payload.get("text").asText()).isEqualTo("Subject\nBody");
  }

  @Test
  void slackOkFalseIsPermanentAndRatelimitedIsRetryable() throws Exception {
    when(response.statusCode()).thenReturn(200);
    when(response.body()).thenReturn("{\"ok\":false,\"error\":\"channel_not_found\"}");
    assertThatThrownBy(() -> adapter(true).dispatch(message()))
        .isInstanceOf(NotificationDeliveryException.class)
        .satisfies(
            ex -> {
              NotificationDeliveryException failure = (NotificationDeliveryException) ex;
              assertThat(failure.getReason()).isEqualTo("SLACK_REJECTED");
              assertThat(failure.isPermanent()).isTrue();
            });

    when(response.body()).thenReturn("{\"ok\":false,\"error\":\"ratelimited\"}");
    assertThatThrownBy(() -> adapter(true).dispatch(message()))
        .isInstanceOf(NotificationDeliveryException.class)
        .satisfies(
            ex -> {
              NotificationDeliveryException failure = (NotificationDeliveryException) ex;
              assertThat(failure.getReason()).isEqualTo("SLACK_RETRYABLE");
              assertThat(failure.isPermanent()).isFalse();
            });
  }

  @Test
  void nonJsonSuccessBodiesStillSucceedWithoutAProviderId() throws Exception {
    when(response.statusCode()).thenReturn(200);
    when(response.body()).thenReturn("not-json");

    assertThat(adapter(true).dispatch(message())).isNull();
    when(response.body()).thenReturn("{\"ok\":true}");
    assertThat(adapter(true).dispatch(message())).isNull();
    when(response.body()).thenReturn("{\"ok\":true,\"ts\":\"\"}");
    assertThat(adapter(true).dispatch(message())).isNull();
    when(response.body()).thenReturn("[1]");
    assertThat(adapter(true).dispatch(message())).isNull();
    when(response.body()).thenReturn("");
    assertThat(adapter(true).dispatch(message())).isNull();
  }

  @Test
  void httpFailuresUseTheSharedRetryClassification() throws Exception {
    when(response.statusCode()).thenReturn(503);
    when(response.body()).thenReturn("unavailable");
    assertThatThrownBy(() -> adapter(true).dispatch(message()))
        .satisfies(ex -> assertThat(((NotificationDeliveryException) ex).isPermanent()).isFalse());

    when(response.statusCode()).thenReturn(400);
    when(response.body()).thenReturn("bad");
    assertThatThrownBy(() -> adapter(true).dispatch(message()))
        .satisfies(ex -> assertThat(((NotificationDeliveryException) ex).isPermanent()).isTrue());
  }

  @Test
  void ioAndInterruptedFailuresAreRetryable() throws Exception {
    when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenThrow(new IOException("down"));
    assertThatThrownBy(() -> adapter(true).dispatch(message()))
        .satisfies(
            ex ->
                assertThat(((NotificationDeliveryException) ex).getReason()).isEqualTo("SLACK_IO"));

    when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenThrow(new InterruptedException("stop"));
    assertThatThrownBy(() -> adapter(true).dispatch(message()))
        .satisfies(
            ex ->
                assertThat(((NotificationDeliveryException) ex).getReason())
                    .isEqualTo("SLACK_INTERRUPTED"));
    assertThat(Thread.interrupted()).isTrue();
  }

  @Test
  void aNonSlackHostIsRejectedBeforeAnyHttpCall() {
    NotificationMessage evil =
        NotificationMessage.of(
            TENANT, "https://evil-hooks.slack.com/services/x", NotificationChannel.SLACK, "s", "b");
    assertThatThrownBy(() -> adapter(true).dispatch(evil))
        .isInstanceOf(NotificationDeliveryException.class)
        .hasMessageContaining("not a valid SLACK");
  }

  private static String body(HttpRequest request) throws Exception {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    CompletableFuture<Void> done = new CompletableFuture<>();
    request
        .bodyPublisher()
        .orElseThrow()
        .subscribe(
            new Flow.Subscriber<>() {
              @Override
              public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
              }

              @Override
              public void onNext(ByteBuffer buffer) {
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                output.writeBytes(bytes);
              }

              @Override
              public void onError(Throwable throwable) {
                done.completeExceptionally(throwable);
              }

              @Override
              public void onComplete() {
                done.complete(null);
              }
            });
    done.get();
    return output.toString(StandardCharsets.UTF_8);
  }
}
