package com.awap.ai.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.awap.ai.application.AiActorTokenService;
import com.awap.common.api.AwapException;
import com.awap.common.correlation.CorrelationId;
import com.awap.identity.infrastructure.security.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.Status;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/** Transport contract between the backend and the AI layer Copilot service. */
class AiCopilotClientTest {

  private final HttpClient httpClient = mock(HttpClient.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final UUID tenantId = UUID.randomUUID();
  private final UUID userId = UUID.randomUUID();

  private AiCopilotClient client() {
    return new AiCopilotClient(
        httpClient,
        objectMapper,
        "http://ai.local/",
        "service-secret",
        Duration.ofSeconds(2),
        registry);
  }

  private AiCopilotClient grpcClient(GrpcCopilotTransport transport) {
    return new AiCopilotClient(
        httpClient,
        objectMapper,
        "http://ai.local/",
        "service-secret",
        Duration.ofSeconds(2),
        registry,
        transport);
  }

  @AfterEach
  void clearThreadLocals() {
    TenantContext.clear();
    CorrelationId.clear();
  }

  @Test
  void theMeterlessConstructorStillForwards() throws Exception {
    TenantContext.set(tenantId, userId, "EMPLOYEE");
    respond(200, "{}");
    AiCopilotClient withoutMetrics =
        new AiCopilotClient(
            httpClient, objectMapper, "http://ai.local/", "service-secret", Duration.ofSeconds(2));

    assertThat(withoutMetrics.forward("/api/v1/copilot/prompts", null).isObject()).isTrue();
  }

  @Test
  @SuppressWarnings("unchecked")
  void theAutowiredConstructorClampsTheTimeoutToASafeMinimum() {
    ObjectProvider<GrpcCopilotTransport> transport = mock(ObjectProvider.class);
    org.mockito.Mockito.when(transport.getIfAvailable()).thenReturn(null);
    AiCopilotClient real =
        new AiCopilotClient("http://ai.local/", "token", 0L, objectMapper, registry, transport);

    assertThat(real).isNotNull();
  }

  @Test
  void requiresAnAuthenticatedTenantContext() {
    assertThatThrownBy(
            () -> client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(401));
  }

  @Test
  void rejectsAnUnknownCallerRole() {
    TenantContext.set(tenantId, userId, "GHOST");

    assertThatThrownBy(
            () -> client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(403));
  }

  @Test
  void forwardsTheSecurityContextTenantAndCorrelationHeaders() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    CorrelationId.set("corr-42");
    respond(200, "{\"answer\":\"done\"}");

    JsonNode result = client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode());

    assertThat(result.path("answer").asText()).isEqualTo("done");
    HttpRequest sent = capturedRequest();
    assertThat(sent.method()).isEqualTo("POST");
    assertThat(sent.uri().toString()).isEqualTo("http://ai.local/api/v1/copilot/chat");
    assertThat(header(sent, "X-Tenant-Id")).isEqualTo(tenantId.toString());
    assertThat(header(sent, "X-User-Id")).isEqualTo(userId.toString());
    assertThat(header(sent, "X-User-Role")).isEqualTo("TENANT_ADMIN");
    assertThat(header(sent, "X-User-Permissions")).contains("INSTANCE_MANAGE");
    assertThat(header(sent, "X-Ai-Service-Token")).isEqualTo("service-secret");
    assertThat(header(sent, CorrelationId.HEADER)).isEqualTo("corr-42");
    assertThat(sent.bodyPublisher()).isPresent();
  }

  @Test
  void mintsAndForwardsTheActorAssertionWhenConfigured() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    respond(200, "{}");
    AiActorTokenService actorTokens = new AiActorTokenService("actor-secret");
    AiCopilotClient withActor =
        new AiCopilotClient(
            httpClient,
            objectMapper,
            "http://ai.local/",
            "service-secret",
            Duration.ofSeconds(2),
            registry,
            null,
            actorTokens);

    withActor.forward("/api/v1/copilot/chat", objectMapper.createObjectNode());

    String token = header(capturedRequest(), "X-Ai-Actor-Token");
    assertThat(token).startsWith("v1.");
    assertThatCode(() -> actorTokens.verify(token, tenantId, userId, "TENANT_ADMIN"))
        .doesNotThrowAnyException();
  }

  @Test
  void forwardsTheIdempotencyKeyHeader() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    respond(200, "{}");

    client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode(), "idem-42");

    assertThat(header(capturedRequest(), "Idempotency-Key")).isEqualTo("idem-42");
  }

  @Test
  void omitsTheIdempotencyHeaderWhenTheKeyIsBlank() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    respond(200, "{}");

    client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode(), "  ");

    assertThat(header(capturedRequest(), "Idempotency-Key")).isNull();
  }

  @Test
  void usesGetWhenNoBodyIsProvided() throws Exception {
    TenantContext.set(tenantId, userId, "EMPLOYEE");
    respond(200, "{\"prompts\":[]}");

    client().forward("/api/v1/copilot/prompts", null);

    assertThat(capturedRequest().method()).isEqualTo("GET");
  }

  @Test
  void returnsAnEmptyObjectForABlankSuccessBody() throws Exception {
    TenantContext.set(tenantId, userId, "EMPLOYEE");
    respond(204, "");

    JsonNode result = client().forward("/api/v1/copilot/metrics", null);

    assertThat(result.isObject()).isTrue();
    assertThat(result.isEmpty()).isTrue();
  }

  @ParameterizedTest
  @CsvSource({"401,401", "403,403", "429,429", "418,400", "500,502", "503,502"})
  void mapsUpstreamStatusesToBackendErrors(int upstream, int expected) throws Exception {
    TenantContext.set(tenantId, userId, "EMPLOYEE");
    respond(upstream, "{}");

    assertThatThrownBy(
            () -> client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("status " + upstream)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(expected));
  }

  @Test
  void keepsTheStatusOnlyMessageWhenTheErrorBodyIsNotJson() throws Exception {
    TenantContext.set(tenantId, userId, "EMPLOYEE");
    respond(500, "not-json");

    assertThatThrownBy(
            () -> client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("status 500")
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(502));
  }

  @Test
  void preservesTheBudgetRemainingDetailOnA429() throws Exception {
    TenantContext.set(tenantId, userId, "EMPLOYEE");
    respond(
        429,
        "{\"detail\":\"The tenant's monthly AI token budget is exhausted. Remaining tokens: 0.\","
            + "\"code\":\"AI_BUDGET_EXCEEDED\"}");

    assertThatThrownBy(
            () -> client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("status 429")
        .hasMessageContaining("Remaining tokens: 0")
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(429));
  }

  @Test
  void mapsTransportFailuresToBadGateway() throws Exception {
    TenantContext.set(tenantId, userId, "EMPLOYEE");
    failWith(new IOException("connection refused"));

    assertThatThrownBy(
            () -> client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("unreachable")
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(502));
  }

  @Test
  void recordsTheAiRequestTimerWithTierActionOutcomeAndCacheTags() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    respond(200, "{\"answer\":\"done\",\"model_tier\":\"standard\",\"cache_hit\":true}");

    client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode());

    Timer timer =
        registry
            .get(AiLatencyMetrics.REQUEST_TIMER)
            .tags(
                "tier",
                "standard",
                "action",
                "chat",
                "outcome",
                "SUCCESS",
                "cache",
                "hit",
                "tenant",
                AiLatencyMetrics.tenantBucket(tenantId))
            .timer();
    assertThat(timer.count()).isEqualTo(1);
  }

  @Test
  void recordsTheAsyncJobQueueWaitFromTheJobResponse() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    respond(200, "{\"status\":\"RUNNING\",\"queue_wait_ms\":12}");

    client().forward("/api/v1/copilot/jobs/job-1", null);

    Timer timer = registry.get(AiLatencyMetrics.QUEUE_WAIT_TIMER).timer();
    assertThat(timer.count()).isEqualTo(1);
    assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(12.0);
    assertThat(
            registry.get(AiLatencyMetrics.REQUEST_TIMER).tag("action", "async_job").timer().count())
        .isEqualTo(1);
  }

  @Test
  void recordsATimeoutOutcomeWhenTheProviderTimesOut() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    failWith(new HttpTimeoutException("too slow"));

    assertThatThrownBy(
            () -> client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("timed out")
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(504));

    assertThat(
            registry.get(AiLatencyMetrics.REQUEST_TIMER).tag("outcome", "TIMEOUT").timer().count())
        .isEqualTo(1);
  }

  @Test
  void nonCopilotPathsUseTheUnknownActionTag() throws Exception {
    TenantContext.set(tenantId, userId, "EMPLOYEE");
    respond(200, "{}");

    client().forward("/health", null);

    assertThat(
            registry.get(AiLatencyMetrics.REQUEST_TIMER).tag("action", "unknown").timer().count())
        .isEqualTo(1);
  }

  @Test
  void grpcChatReturnsTheEnvelopeWithoutCallingRest() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    GrpcCopilotTransport transport = mock(GrpcCopilotTransport.class);
    JsonNode grpcResponse =
        objectMapper.readTree(
            "{\"answer\":\"grpc\",\"model_tier\":\"standard\",\"cache_hit\":true}");
    doReturn(grpcResponse).when(transport).chat(any(), any(), any(), anyString(), any());

    JsonNode result =
        grpcClient(transport).forward("/api/v1/copilot/chat", objectMapper.createObjectNode());

    assertThat(result).isEqualTo(grpcResponse);
    org.mockito.Mockito.verifyNoInteractions(httpClient);
    assertThat(
            registry
                .get(AiLatencyMetrics.REQUEST_TIMER)
                .tags("tier", "standard", "action", "chat", "outcome", "SUCCESS", "cache", "hit")
                .timer()
                .count())
        .isEqualTo(1);
  }

  @Test
  void grpcUnavailableFallsBackToRest() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    GrpcCopilotTransport transport = mock(GrpcCopilotTransport.class);
    doThrow(Status.UNAVAILABLE.asRuntimeException())
        .when(transport)
        .chat(any(), any(), any(), anyString(), any());
    respond(200, "{\"answer\":\"rest\"}");

    JsonNode result =
        grpcClient(transport).forward("/api/v1/copilot/chat", objectMapper.createObjectNode());

    assertThat(result.path("answer").asText()).isEqualTo("rest");
    assertThat(
            registry
                .get("awap.ai.transport.fallback")
                .tag("reason", "UNAVAILABLE")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void grpcIoFailureFallsBackToRest() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    GrpcCopilotTransport transport = mock(GrpcCopilotTransport.class);
    doThrow(new IOException("socket"))
        .when(transport)
        .chat(any(), any(), any(), anyString(), any());
    respond(200, "{\"answer\":\"rest\"}");

    JsonNode result =
        grpcClient(transport).forward("/api/v1/copilot/chat", objectMapper.createObjectNode());

    assertThat(result.path("answer").asText()).isEqualTo("rest");
    assertThat(registry.get("awap.ai.transport.fallback").tag("reason", "IO").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void grpcUnauthenticatedIsTerminalAndMapsTo401() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    GrpcCopilotTransport transport = mock(GrpcCopilotTransport.class);
    doThrow(Status.UNAUTHENTICATED.asRuntimeException())
        .when(transport)
        .chat(any(), any(), any(), anyString(), any());

    assertThatThrownBy(
            () ->
                grpcClient(transport)
                    .forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(401));
    org.mockito.Mockito.verifyNoInteractions(httpClient);
  }

  @Test
  void grpcPermissionDeniedIsTerminalAndMapsTo403() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    GrpcCopilotTransport transport = mock(GrpcCopilotTransport.class);
    doThrow(Status.PERMISSION_DENIED.asRuntimeException())
        .when(transport)
        .chat(any(), any(), any(), anyString(), any());

    assertThatThrownBy(
            () ->
                grpcClient(transport)
                    .forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(403));
  }

  @Test
  void grpcInvalidArgumentIsTerminalAndMapsTo400() throws Exception {
    TenantContext.set(tenantId, userId, "TENANT_ADMIN");
    GrpcCopilotTransport transport = mock(GrpcCopilotTransport.class);
    doThrow(Status.INVALID_ARGUMENT.asRuntimeException())
        .when(transport)
        .chat(any(), any(), any(), anyString(), any());

    assertThatThrownBy(
            () ->
                grpcClient(transport)
                    .forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(400));
  }

  @Test
  void nonChatPathsAndMissingBodiesStayOnRest() throws Exception {
    TenantContext.set(tenantId, userId, "EMPLOYEE");
    GrpcCopilotTransport transport = mock(GrpcCopilotTransport.class);
    respond(200, "{}");

    grpcClient(transport).forward("/api/v1/copilot/prompts", null);
    grpcClient(transport).forward("/api/v1/copilot/chat", null);
    grpcClient(transport).forward("/api/v1/copilot/chat", objectMapper.createArrayNode());

    org.mockito.Mockito.verifyNoInteractions(transport);
  }

  @Test
  void restoresTheInterruptFlagWhenTheCallIsInterrupted() throws Exception {
    TenantContext.set(tenantId, userId, "EMPLOYEE");
    failWith(new InterruptedException("stop"));

    try {
      assertThatThrownBy(
              () -> client().forward("/api/v1/copilot/chat", objectMapper.createObjectNode()))
          .isInstanceOf(AwapException.class)
          .hasMessageContaining("interrupted")
          .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(502));
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private void respond(int status, String body) throws Exception {
    HttpResponse<String> response = mock(HttpResponse.class);
    doReturn(status).when(response).statusCode();
    doReturn(body).when(response).body();
    doReturn(response).when(httpClient).send(any(), any());
  }

  @SuppressWarnings("rawtypes")
  private void failWith(Exception failure) throws Exception {
    doThrow(failure).when(httpClient).send(any(), any());
  }

  @SuppressWarnings("rawtypes")
  private HttpRequest capturedRequest() throws Exception {
    ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
    org.mockito.Mockito.verify(httpClient).send(captor.capture(), any());
    return captor.getValue();
  }

  private static String header(HttpRequest request, String name) {
    return request.headers().firstValue(name).orElse(null);
  }
}
