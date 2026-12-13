package com.awap.ai.infrastructure;

import com.awap.ai.application.AiActorTokenService;
import com.awap.ai.grpc.v1.CopilotRequest;
import com.awap.ai.grpc.v1.CopilotResponse;
import com.awap.ai.grpc.v1.CopilotServiceGrpc;
import com.awap.ai.grpc.v1.SecurityContext;
import com.awap.common.correlation.CorrelationId;
import com.awap.identity.domain.Role;
import com.awap.identity.infrastructure.security.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ListValue;
import com.google.protobuf.NullValue;
import com.google.protobuf.Struct;
import com.google.protobuf.util.JsonFormat;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;
import java.io.IOException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Typed gRPC client for the AI layer (issue #291).
 *
 * <p>The protobuf contract lives in {@code contracts/proto/ai/v1/copilot.proto}. Responses are
 * rendered back to JSON with proto field names preserved, which is exactly the REST envelope, so
 * the SPA contract does not change with the transport.
 */
@Component
@ConditionalOnProperty(name = "awap.ai.copilot.transport", havingValue = "grpc")
public class GrpcCopilotTransport implements AutoCloseable {

  static final Metadata.Key<String> TENANT_KEY =
      Metadata.Key.of("x-tenant-id", Metadata.ASCII_STRING_MARSHALLER);
  static final Metadata.Key<String> USER_KEY =
      Metadata.Key.of("x-user-id", Metadata.ASCII_STRING_MARSHALLER);
  static final Metadata.Key<String> ROLE_KEY =
      Metadata.Key.of("x-user-role", Metadata.ASCII_STRING_MARSHALLER);
  static final Metadata.Key<String> PERMISSIONS_KEY =
      Metadata.Key.of("x-user-permissions", Metadata.ASCII_STRING_MARSHALLER);
  static final Metadata.Key<String> SERVICE_TOKEN_KEY =
      Metadata.Key.of("x-ai-service-token", Metadata.ASCII_STRING_MARSHALLER);
  static final Metadata.Key<String> ACTOR_TOKEN_KEY =
      Metadata.Key.of("x-ai-actor-token", Metadata.ASCII_STRING_MARSHALLER);
  static final Metadata.Key<String> CORRELATION_KEY =
      Metadata.Key.of(
          CorrelationId.HEADER.toLowerCase(java.util.Locale.ROOT),
          Metadata.ASCII_STRING_MARSHALLER);
  static final Metadata.Key<String> IDEMPOTENCY_KEY =
      Metadata.Key.of("idempotency-key", Metadata.ASCII_STRING_MARSHALLER);

  /** Context fields that carry the server-issued proposal, never the tool payload (issue 536). */
  static final String PROPOSAL_ID_FIELD = "proposalId";

  static final String PROPOSAL_HASH_FIELD = "proposalHash";

  private final ManagedChannel channel;
  private final CopilotServiceGrpc.CopilotServiceBlockingStub stub;
  private final ObjectMapper objectMapper;
  private final long deadlineMs;
  private final String serviceToken;
  private final AiActorTokenService actorTokens;

  /** Compatibility constructor without actor assertions (tests and probes). */
  public GrpcCopilotTransport(
      String host, int port, long deadlineMs, String serviceToken, ObjectMapper objectMapper) {
    this(host, port, deadlineMs, serviceToken, objectMapper, AiActorTokenService.disabled());
  }

  @Autowired
  public GrpcCopilotTransport(
      @Value("${awap.ai.copilot.grpc.host:localhost}") String host,
      @Value("${awap.ai.copilot.grpc.port:50051}") int port,
      @Value("${awap.ai.copilot.timeout-ms:10000}") long deadlineMs,
      @Value("${awap.ai.internal-token:}") String serviceToken,
      ObjectMapper objectMapper,
      AiActorTokenService actorTokens) {
    this(
        ManagedChannelBuilder.forAddress(host, port).usePlaintext().build(),
        objectMapper,
        deadlineMs,
        serviceToken,
        actorTokens);
  }

  public GrpcCopilotTransport(
      ManagedChannel channel, ObjectMapper objectMapper, long deadlineMs, String serviceToken) {
    this(channel, objectMapper, deadlineMs, serviceToken, AiActorTokenService.disabled());
  }

  public GrpcCopilotTransport(
      ManagedChannel channel,
      ObjectMapper objectMapper,
      long deadlineMs,
      String serviceToken,
      AiActorTokenService actorTokens) {
    this.channel = channel;
    this.stub = CopilotServiceGrpc.newBlockingStub(channel);
    this.objectMapper = objectMapper;
    this.deadlineMs = Math.max(1L, deadlineMs);
    this.serviceToken = serviceToken;
    this.actorTokens = actorTokens;
  }

  /** Sends one Chat RPC and returns the response rendered as the REST JSON envelope. */
  public JsonNode chat(
      JsonNode body,
      TenantContext.Context context,
      Role role,
      String permissions,
      String idempotencyKey)
      throws IOException {
    Metadata headers = new Metadata();
    headers.put(TENANT_KEY, context.tenantId().toString());
    headers.put(USER_KEY, context.userId().toString());
    headers.put(ROLE_KEY, role.name());
    headers.put(PERMISSIONS_KEY, permissions == null ? "" : permissions);
    headers.put(CORRELATION_KEY, CorrelationId.currentOrDefault());
    if (serviceToken != null && !serviceToken.isBlank()) {
      headers.put(SERVICE_TOKEN_KEY, serviceToken);
    }
    if (actorTokens != null && actorTokens.configured()) {
      headers.put(
          ACTOR_TOKEN_KEY, actorTokens.mint(context.tenantId(), context.userId(), role.name()));
    }
    if (idempotencyKey != null && !idempotencyKey.isBlank()) {
      headers.put(IDEMPOTENCY_KEY, idempotencyKey);
    }
    CopilotResponse response =
        stub.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
            .chat(toRequest(body, context, role, permissions, idempotencyKey, deadlineMs));
    String json =
        JsonFormat.printer()
            .preservingProtoFieldNames()
            .omittingInsignificantWhitespace()
            .print(response);
    return objectMapper.readTree(json);
  }

  static CopilotRequest toRequest(
      JsonNode body,
      TenantContext.Context context,
      Role role,
      String permissions,
      String idempotencyKey,
      long deadlineMs) {
    CopilotRequest.Builder builder =
        CopilotRequest.newBuilder()
            .setMessage(body.path("message").asText(""))
            .setDeadlineMs(deadlineMs)
            .setSecurity(
                SecurityContext.newBuilder()
                    .setTenantId(context.tenantId().toString())
                    .setUserId(context.userId().toString())
                    .setRole(role.name())
                    .addAllPermissions(splitPermissions(permissions))
                    .setCorrelationId(CorrelationId.currentOrDefault())
                    .build());
    if (body.hasNonNull("action")) {
      builder.setAction(body.get("action").asText());
    }
    JsonNode requestContext = body.get("context");
    Struct contextStruct =
        requestContext != null && requestContext.isObject()
            ? withProposalBinding(toStruct(requestContext), body)
            : withProposalBinding(Struct.getDefaultInstance(), body);
    if (contextStruct.getFieldsCount() > 0) {
      builder.setContext(contextStruct);
    }
    // Issue 536: a client-supplied flag is never an execution permit. The confirmation is derived
    // from the server-issued proposal the caller presents, and the AI layer re-validates the hash.
    builder.setConfirmHighRisk(confirmationRequested(body, contextStruct));
    if (idempotencyKey != null && !idempotencyKey.isBlank()) {
      builder.setIdempotencyKey(idempotencyKey);
    }
    return builder.build();
  }

  /**
   * Copies the caller's proposal binding into the request context so the AI layer can validate it.
   *
   * <p>The protobuf contract carries free-form context only; the proposal id and hash therefore
   * travel with the tool payload instead of a boolean the transport would have to trust.
   */
  static Struct withProposalBinding(Struct base, JsonNode body) {
    String proposalId = text(body.path("proposal_id"));
    String proposalHash = text(body.path("proposal_hash"));
    if (proposalId == null && proposalHash == null) {
      return base;
    }
    Struct.Builder builder = base.toBuilder();
    if (proposalId != null) {
      builder.putFields(
          PROPOSAL_ID_FIELD,
          com.google.protobuf.Value.newBuilder().setStringValue(proposalId).build());
    }
    if (proposalHash != null) {
      builder.putFields(
          PROPOSAL_HASH_FIELD,
          com.google.protobuf.Value.newBuilder().setStringValue(proposalHash).build());
    }
    return builder.build();
  }

  /**
   * A confirmation is requested only when the body carries an explicit confirmation <em>and</em>
   * the proposal binding to back it. A bare {@code confirm_high_risk=true} is dropped here so it
   * can never reach the AI layer as an execution permit (issue 536).
   */
  static boolean confirmationRequested(JsonNode body, Struct contextStruct) {
    if (!body.path("confirm_high_risk").asBoolean(false)) {
      return false;
    }
    return hasText(contextStruct, PROPOSAL_ID_FIELD) && hasText(contextStruct, PROPOSAL_HASH_FIELD);
  }

  private static boolean hasText(Struct struct, String field) {
    if (!struct.containsFields(field)) {
      return false;
    }
    com.google.protobuf.Value value = struct.getFieldsOrThrow(field);
    return value.getKindCase() == com.google.protobuf.Value.KindCase.STRING_VALUE
        && !value.getStringValue().isBlank();
  }

  private static String text(JsonNode node) {
    if (node == null || node.isMissingNode() || node.isNull()) {
      return null;
    }
    String value = node.asText("");
    return value.isBlank() ? null : value;
  }

  static List<String> splitPermissions(String permissions) {
    if (permissions == null || permissions.isBlank()) {
      return List.of();
    }
    return Arrays.stream(permissions.split(","))
        .map(String::trim)
        .filter(value -> !value.isEmpty())
        .toList();
  }

  static Struct toStruct(JsonNode node) {
    Struct.Builder builder = Struct.newBuilder();
    Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
    while (fields.hasNext()) {
      Map.Entry<String, JsonNode> field = fields.next();
      builder.putFields(field.getKey(), toValue(field.getValue()));
    }
    return builder.build();
  }

  /** Converts a JSON value into a protobuf Value, preserving objects, arrays and scalar types. */
  static com.google.protobuf.Value toValue(JsonNode node) {
    com.google.protobuf.Value.Builder builder = com.google.protobuf.Value.newBuilder();
    if (node == null || node.isNull()) {
      return builder.setNullValue(NullValue.NULL_VALUE).build();
    }
    if (node.isObject()) {
      return builder.setStructValue(toStruct(node)).build();
    }
    if (node.isArray()) {
      ListValue.Builder list = ListValue.newBuilder();
      node.forEach(element -> list.addValues(toValue(element)));
      return builder.setListValue(list).build();
    }
    if (node.isBoolean()) {
      return builder.setBoolValue(node.asBoolean()).build();
    }
    if (node.isNumber()) {
      return builder.setNumberValue(node.asDouble()).build();
    }
    return builder.setStringValue(node.asText()).build();
  }

  @Override
  public void close() {
    channel.shutdownNow();
  }
}
