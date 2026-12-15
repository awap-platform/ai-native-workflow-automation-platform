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

/** Wire-level tests for the Microsoft Teams workflow-webhook transport. */
class TeamsChannelAdapterTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final String WEBHOOK =
      "https://acme.webhook.office.com/webhookb2/00000000-0000-0000-0000-000000000000";

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final HttpClient client = mock(HttpClient.class);

  @SuppressWarnings("unchecked")
  private final HttpResponse<String> response = mock(HttpResponse.class);

  @BeforeEach
  void setUp() throws Exception {
    when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenReturn(response);
  }

  private TeamsChannelAdapter adapter(boolean enabled) {
    NotificationProviderProperties.Teams settings = new NotificationProviderProperties.Teams();
    settings.setEnabled(enabled);
    settings.setTimeoutMs(2_000L);
    return new TeamsChannelAdapter(settings, objectMapper, client);
  }

  private static NotificationMessage message() {
    return NotificationMessage.of(TENANT, WEBHOOK, NotificationChannel.TEAMS, "Subject", "Body");
  }

  @Test
  void disabledTransportLogsOnlyAndNeverCallsTeams() throws Exception {
    assertThat(adapter(false).dispatch(message())).isNull();
    verify(client, never()).send(any(), any());
  }

  @Test
  void postsAnAdaptiveCardAndReturnsNoProviderId() throws Exception {
    when(response.statusCode()).thenReturn(200);
    when(response.body()).thenReturn("1");

    assertThat(adapter(true).dispatch(message())).isNull();

    ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
    verify(client).send(request.capture(), any());
    assertThat(request.getValue().uri().toString()).isEqualTo(WEBHOOK);
    JsonNode payload = objectMapper.readTree(body(request.getValue()));
    assertThat(payload.get("type").asText()).isEqualTo("message");
    JsonNode attachment = payload.get("attachments").get(0);
    assertThat(attachment.get("contentType").asText())
        .isEqualTo("application/vnd.microsoft.card.adaptive");
    JsonNode content = attachment.get("content");
    assertThat(content.get("type").asText()).isEqualTo("AdaptiveCard");
    assertThat(content.get("body").get(0).get("text").asText()).isEqualTo("Subject");
    assertThat(content.get("body").get(1).get("text").asText()).isEqualTo("Body");
  }

  @Test
  void failureStatusesUseTheSharedRetryClassification() throws Exception {
    when(response.statusCode()).thenReturn(429);
    when(response.body()).thenReturn("slow down");
    assertThatThrownBy(() -> adapter(true).dispatch(message()))
        .satisfies(ex -> assertThat(((NotificationDeliveryException) ex).isPermanent()).isFalse());

    when(response.statusCode()).thenReturn(500);
    when(response.body()).thenReturn("oops");
    assertThatThrownBy(() -> adapter(true).dispatch(message()))
        .satisfies(ex -> assertThat(((NotificationDeliveryException) ex).isPermanent()).isFalse());

    when(response.statusCode()).thenReturn(404);
    when(response.body()).thenReturn("gone");
    assertThatThrownBy(() -> adapter(true).dispatch(message()))
        .satisfies(ex -> assertThat(((NotificationDeliveryException) ex).isPermanent()).isTrue());
  }

  @Test
  void ioErrorsAreRetryable() throws Exception {
    when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenThrow(new IOException("reset"));
    assertThatThrownBy(() -> adapter(true).dispatch(message()))
        .satisfies(
            ex ->
                assertThat(((NotificationDeliveryException) ex).getReason()).isEqualTo("TEAMS_IO"));
  }

  @Test
  void aNonTeamsHostIsRejectedBeforeAnyHttpCall() {
    NotificationMessage evil =
        NotificationMessage.of(
            TENANT, "https://attacker.example/webhook", NotificationChannel.TEAMS, "s", "b");
    assertThatThrownBy(() -> adapter(true).dispatch(evil))
        .isInstanceOf(NotificationDeliveryException.class)
        .hasMessageContaining("not a valid TEAMS");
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
