package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.awap.identity.application.TenantSignupVerificationRequested;
import com.awap.identity.infrastructure.security.TenantSessionBinding;
import com.awap.notification.domain.NotificationChannel;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;

/**
 * Signup verification delivery: template variables, RLS binding and the logging guard (issue 522).
 */
class TenantSignupVerificationListenerTest {

  private static final Instant EXPIRES_AT = Instant.parse("2026-12-06T10:00:00Z");
  private static final String RAW_TOKEN = "abc-123_XYZ";
  private static final String BASE_URL = "https://app.awap.example";
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID TOKEN_ID = UUID.randomUUID();

  private NotificationEnqueuer enqueuer;
  private TenantSessionBinding sessionBinding;
  private ObjectMapper objectMapper;
  private ListAppender<ILoggingEvent> logs;

  @BeforeEach
  void setUp() {
    enqueuer = mock(NotificationEnqueuer.class);
    sessionBinding = mock(TenantSessionBinding.class);
    objectMapper = new ObjectMapper();
    Logger logger = (Logger) LoggerFactory.getLogger(TenantSignupVerificationListener.class);
    logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
  }

  @AfterEach
  void tearDown() {
    Logger logger = (Logger) LoggerFactory.getLogger(TenantSignupVerificationListener.class);
    logger.detachAppender(logs);
  }

  private TenantSignupVerificationListener listener(String baseUrl, boolean logLink) {
    return new TenantSignupVerificationListener(
        enqueuer, sessionBinding, objectMapper, baseUrl, "en", logLink);
  }

  private static TenantSignupVerificationRequested request(String adminEmail, String adminName) {
    return new TenantSignupVerificationRequested(
        TENANT, "acme-corp", "Acme Corp", adminName, adminEmail, TOKEN_ID, RAW_TOKEN, EXPIRES_AT);
  }

  @Test
  void enqueuesOneEmailInsideTheBoundTenant() {
    listener(BASE_URL, false).onVerificationRequested(request("admin@acme.com", "Admin User"));

    InOrder order = inOrder(sessionBinding, enqueuer);
    order.verify(sessionBinding).bind(TENANT);
    ArgumentCaptor<String> variables = ArgumentCaptor.forClass(String.class);
    order
        .verify(enqueuer)
        .enqueue(
            eq(TENANT),
            eq("admin@acme.com"),
            eq(NotificationChannel.EMAIL),
            eq(TenantSignupVerificationListener.TEMPLATE_KEY),
            eq("en"),
            variables.capture(),
            anyString(),
            eq(TOKEN_ID.toString()),
            eq(NotificationService.DEFAULT_EVENT_TYPE));

    Map<String, String> rendered = parse(variables.getValue());
    assertThat(rendered)
        .containsEntry("tenantName", "Acme Corp")
        .containsEntry("adminName", "Admin User")
        .containsEntry("verifyUrl", BASE_URL + "/register/verify?token=" + RAW_TOKEN)
        .containsEntry("expiresAt", EXPIRES_AT.toString());
  }

  @Test
  void theTokenStaysOutOfTheLogByDefault() {
    listener(BASE_URL, false).onVerificationRequested(request("admin@acme.com", "Admin User"));

    assertThat(logs.list)
        .isNotEmpty()
        .allSatisfy(event -> assertThat(event.getFormattedMessage()).doesNotContain(RAW_TOKEN))
        .anySatisfy(
            event -> assertThat(event.getFormattedMessage()).contains("tokenId=" + TOKEN_ID));
  }

  @Test
  void theLinkIsLoggedOnlyWhenTheFlagIsOn() {
    listener(BASE_URL, true).onVerificationRequested(request("admin@acme.com", "Admin User"));

    assertThat(logs.list)
        .anySatisfy(
            event ->
                assertThat(event.getFormattedMessage())
                    .contains(BASE_URL + "/register/verify?token=" + RAW_TOKEN));
  }

  @Test
  void aTrailingSlashAndAnEmptyBaseUrlStillProduceOneSlash() {
    listener(BASE_URL + "///", false)
        .onVerificationRequested(request("admin@acme.com", "Admin User"));
    listener(null, false).onVerificationRequested(request("admin@acme.com", "Admin User"));

    ArgumentCaptor<String> variables = ArgumentCaptor.forClass(String.class);
    verify(enqueuer, org.mockito.Mockito.times(2))
        .enqueue(
            any(),
            anyString(),
            any(),
            anyString(),
            anyString(),
            variables.capture(),
            anyString(),
            any(),
            anyString());
    Map<String, String> first = parse(variables.getAllValues().get(0));
    Map<String, String> second = parse(variables.getAllValues().get(1));
    assertThat(first.get("verifyUrl")).isEqualTo(BASE_URL + "/register/verify?token=" + RAW_TOKEN);
    assertThat(second.get("verifyUrl"))
        .isEqualTo("http://localhost:3000/register/verify?token=" + RAW_TOKEN);
  }

  @Test
  void aMissingAdminNameRendersAnEmptyValueInsteadOfFailing() {
    listener(BASE_URL, false).onVerificationRequested(request("admin@acme.com", null));

    ArgumentCaptor<String> variables = ArgumentCaptor.forClass(String.class);
    verify(enqueuer)
        .enqueue(
            any(),
            anyString(),
            any(),
            anyString(),
            anyString(),
            variables.capture(),
            anyString(),
            any(),
            anyString());
    assertThat(parse(variables.getValue())).containsEntry("adminName", "");
  }

  @Test
  void theEmailAddressIsMaskedInTheAuditLine() {
    listener(BASE_URL, false).onVerificationRequested(request("a@short", "Admin"));
    listener(BASE_URL, false).onVerificationRequested(request(null, "Admin"));

    assertThat(logs.list)
        .allSatisfy(event -> assertThat(event.getFormattedMessage()).doesNotContain("a@short"))
        .anySatisfy(event -> assertThat(event.getFormattedMessage()).contains("email=**"));
  }

  @Test
  void aSerializationFailureIsReportedInsteadOfSendingAGarbledMessage() {
    ObjectMapper broken = mock(ObjectMapper.class);
    TenantSignupVerificationListener failing =
        new TenantSignupVerificationListener(
            enqueuer, sessionBinding, broken, BASE_URL, "en", false);
    try {
      when(broken.writeValueAsString(any())).thenThrow(new JsonProcessingException("boom") {});
    } catch (JsonProcessingException impossible) {
      throw new AssertionError(impossible);
    }

    assertThatThrownBy(
            () -> failing.onVerificationRequested(request("admin@acme.com", "Admin User")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("template variables");
  }

  private Map<String, String> parse(String json) {
    try {
      return objectMapper.readValue(json, new TypeReference<Map<String, String>>() {});
    } catch (JsonProcessingException ex) {
      throw new AssertionError(ex);
    }
  }
}
