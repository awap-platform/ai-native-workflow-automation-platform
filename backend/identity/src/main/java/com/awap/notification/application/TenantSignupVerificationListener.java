package com.awap.notification.application;

import com.awap.identity.application.TenantSignupVerificationRequested;
import com.awap.identity.infrastructure.security.TenantSessionBinding;
import com.awap.notification.domain.NotificationChannel;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Turns a pending signup into a durable verification message (issue 522).
 *
 * <p>Before this listener the signup only logged a line, so a self-service tenant could never be
 * activated in an environment without somebody reading the log. The listener runs synchronously on
 * the signup transaction: the delivery row is written by that transaction, so a rollback removes it
 * and nothing is sent, while {@link NotificationRetryScheduler} performs the provider call after
 * the commit. Identity publishes the request instead of calling this module, because a direct call
 * would close a module cycle.
 *
 * <p>Signup is unauthenticated, so there is no tenant context to propagate: the tenant that was
 * just created is bound to the transaction explicitly, otherwise the RLS policy on {@code
 * notification_deliveries} rejects the insert.
 *
 * <p>The verification token is never logged unless {@code awap.tenant-signup.log-verification-link}
 * is on; the flag exists for local debugging only.
 */
@Component
public class TenantSignupVerificationListener {

  /** Template key of the built-in e-mail copy; a tenant can override it after activation. */
  public static final String TEMPLATE_KEY = "tenant-signup-verification";

  private static final String DEDUPE_PREFIX = "tenant-signup-verification:";

  private static final Logger LOGGER =
      LoggerFactory.getLogger(TenantSignupVerificationListener.class);

  private final NotificationEnqueuer enqueuer;
  private final TenantSessionBinding tenantSessionBinding;
  private final ObjectMapper objectMapper;
  private final String publicBaseUrl;
  private final String locale;
  private final boolean logVerificationLink;

  @Autowired
  public TenantSignupVerificationListener(
      NotificationEnqueuer enqueuer,
      TenantSessionBinding tenantSessionBinding,
      ObjectMapper objectMapper,
      @Value("${awap.public-base-url:http://localhost:3000}") String publicBaseUrl,
      @Value("${awap.notification.default-locale:en}") String locale,
      @Value("${awap.tenant-signup.log-verification-link:false}") boolean logVerificationLink) {
    this.enqueuer = enqueuer;
    this.tenantSessionBinding = tenantSessionBinding;
    this.objectMapper = objectMapper;
    this.publicBaseUrl = trimTrailingSlash(publicBaseUrl);
    this.locale = locale == null || locale.isBlank() ? "en" : locale.trim();
    this.logVerificationLink = logVerificationLink;
  }

  @EventListener
  public void onVerificationRequested(TenantSignupVerificationRequested request) {
    String verifyUrl = verifyUrl(request.rawToken());
    Map<String, String> variables = new LinkedHashMap<>();
    variables.put("tenantName", request.tenantName());
    variables.put("adminName", request.adminName() == null ? "" : request.adminName());
    variables.put("verifyUrl", verifyUrl);
    variables.put("expiresAt", request.expiresAt().toString());
    tenantSessionBinding.bind(request.tenantId());
    enqueuer.enqueue(
        request.tenantId(),
        request.adminEmail(),
        NotificationChannel.EMAIL,
        TEMPLATE_KEY,
        locale,
        toJson(variables),
        DEDUPE_PREFIX + request.tokenId(),
        request.tokenId().toString(),
        NotificationService.DEFAULT_EVENT_TYPE);
    log(request, verifyUrl);
  }

  /** The public verification link a recipient clicks; also used by the resend path. */
  public String verifyUrl(String rawToken) {
    return publicBaseUrl
        + "/register/verify?token="
        + URLEncoder.encode(rawToken, StandardCharsets.UTF_8);
  }

  private void log(TenantSignupVerificationRequested request, String verifyUrl) {
    if (logVerificationLink) {
      LOGGER.info(
          "Tenant verification link issued: tenantId={} email={} expiresAt={} verifyUrl={}",
          request.tenantId(),
          mask(request.adminEmail()),
          request.expiresAt(),
          verifyUrl);
      return;
    }
    LOGGER.info(
        "Tenant verification e-mail enqueued: tenantId={} slug={} email={} expiresAt={}"
            + " tokenId={}",
        request.tenantId(),
        request.tenantSlug(),
        mask(request.adminEmail()),
        request.expiresAt(),
        request.tokenId());
  }

  private String toJson(Map<String, String> variables) {
    try {
      return objectMapper.writeValueAsString(variables);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("Failed to serialize the signup template variables", ex);
    }
  }

  private static String trimTrailingSlash(String url) {
    String value = url == null ? "" : url.trim();
    String trimmed = value.replaceAll("/+$", "");
    return trimmed.isEmpty() ? "http://localhost:3000" : trimmed;
  }

  private static String mask(String value) {
    if (value == null) {
      return "**";
    }
    int at = value.indexOf('@');
    return at > 1 ? value.charAt(0) + "***" + value.substring(at) : "**";
  }
}
