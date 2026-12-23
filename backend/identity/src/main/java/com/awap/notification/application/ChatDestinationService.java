package com.awap.notification.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.notification.domain.ChatDestination;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.infrastructure.ChatDestinationRepository;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Tenant chat webhook destinations with allowlist validation, masking, audit and probe limits. */
@Service
public class ChatDestinationService {

  static final String AUDIT_ENTITY_TYPE = "CHAT_DESTINATION";
  static final String CREATED_ACTION = "CHAT_DESTINATION_CREATED";
  static final String UPDATED_ACTION = "CHAT_DESTINATION_UPDATED";
  static final String DELETED_ACTION = "CHAT_DESTINATION_DELETED";
  static final String TESTED_ACTION = "CHAT_DESTINATION_TESTED";
  public static final String CHANGED_METRIC = "awap.notification.chat_destinations.changed";
  public static final String PROBE_METRIC = "awap.notification.chat_destinations.probed";
  public static final int PROBE_LIMIT_PER_MINUTE = 5;

  private static final Map<NotificationChannel, List<String>> ALLOWED_HOSTS =
      Map.of(
          NotificationChannel.SLACK, List.of("hooks.slack.com"),
          NotificationChannel.TEAMS,
              List.of(
                  "webhook.office.com",
                  "webhook.office365.com",
                  "logic.azure.com",
                  "environment.api.powerplatform.com"));
  private static final Set<NotificationChannel> CHAT_CHANNELS =
      Set.of(NotificationChannel.SLACK, NotificationChannel.TEAMS);

  private final ChatDestinationRepository repository;
  private final OrganizationAuditEventRepository auditRepository;
  private final WebhookProbe probe;
  private final MeterRegistry meterRegistry;
  private final Clock clock;
  private final Set<String> testHttpHosts;
  private final ConcurrentHashMap<String, Deque<Instant>> probes = new ConcurrentHashMap<>();

  @Autowired
  public ChatDestinationService(
      ChatDestinationRepository repository,
      OrganizationAuditEventRepository auditRepository,
      WebhookProbe probe,
      MeterRegistry meterRegistry,
      @Value("${awap.notification.chat-destinations.test-http-hosts:}") String testHttpHosts) {
    this(
        repository,
        auditRepository,
        probe,
        meterRegistry,
        Clock.systemUTC(),
        parseTestHosts(testHttpHosts));
  }

  public ChatDestinationService(
      ChatDestinationRepository repository,
      OrganizationAuditEventRepository auditRepository,
      WebhookProbe probe,
      MeterRegistry meterRegistry,
      Clock clock) {
    this(repository, auditRepository, probe, meterRegistry, clock, Set.of());
  }

  public ChatDestinationService(
      ChatDestinationRepository repository,
      OrganizationAuditEventRepository auditRepository,
      WebhookProbe probe,
      MeterRegistry meterRegistry,
      Clock clock,
      Set<String> testHttpHosts) {
    this.repository = repository;
    this.auditRepository = auditRepository;
    this.probe = probe;
    this.meterRegistry = meterRegistry;
    this.clock = clock;
    this.testHttpHosts = Set.copyOf(testHttpHosts);
  }

  @Transactional(readOnly = true)
  public List<ChatDestination> list(UUID tenantId) {
    return repository.findByTenantId(tenantId);
  }

  @Transactional
  public ChatDestination create(
      UUID tenantId, UUID actorId, String channelRaw, String nameRaw, String urlRaw) {
    NotificationChannel channel = parseChatChannel(channelRaw);
    String name = validateName(nameRaw);
    String url = validateWebhookUrl(channel, urlRaw);
    Instant now = clock.instant();
    ChatDestination destination =
        new ChatDestination(UUID.randomUUID(), tenantId, channel, name, url, true, now, now, null);
    try {
      repository.insert(destination, actorId);
    } catch (DataIntegrityViolationException ex) {
      throw AwapException.conflict("A chat destination with this name already exists.");
    }
    audit(tenantId, actorId, CREATED_ACTION, destination);
    meterRegistry
        .counter(CHANGED_METRIC, "action", "created", "channel", channel.name())
        .increment();
    return destination;
  }

  @Transactional
  public ChatDestination update(
      UUID tenantId,
      UUID actorId,
      UUID id,
      String channelRaw,
      String nameRaw,
      String urlRaw,
      Boolean enabled) {
    ChatDestination current = require(tenantId, id);
    NotificationChannel channel = parseChatChannel(channelRaw);
    String name = validateName(nameRaw);
    String url = validateWebhookUrl(channel, urlRaw);
    Instant now = clock.instant();
    ChatDestination updated =
        new ChatDestination(
            current.id(),
            tenantId,
            channel,
            name,
            url,
            enabled == null ? current.enabled() : enabled,
            current.createdAt(),
            now,
            null);
    try {
      repository.update(updated, actorId);
    } catch (DataIntegrityViolationException ex) {
      throw AwapException.conflict("A chat destination with this name already exists.");
    }
    audit(tenantId, actorId, UPDATED_ACTION, updated);
    meterRegistry
        .counter(CHANGED_METRIC, "action", "updated", "channel", channel.name())
        .increment();
    return updated;
  }

  @Transactional
  public ChatDestination toggle(UUID tenantId, UUID actorId, UUID id) {
    ChatDestination current = require(tenantId, id);
    Instant now = clock.instant();
    ChatDestination toggled =
        new ChatDestination(
            current.id(),
            tenantId,
            current.channel(),
            current.name(),
            current.webhookUrl(),
            !current.enabled(),
            current.createdAt(),
            now,
            null);
    repository.update(toggled, actorId);
    audit(tenantId, actorId, UPDATED_ACTION, toggled);
    meterRegistry
        .counter(CHANGED_METRIC, "action", "toggled", "channel", current.channel().name())
        .increment();
    return toggled;
  }

  @Transactional
  public void delete(UUID tenantId, UUID actorId, UUID id) {
    ChatDestination current = require(tenantId, id);
    repository.softDelete(id, tenantId, actorId, clock.instant());
    audit(tenantId, actorId, DELETED_ACTION, current);
    meterRegistry
        .counter(CHANGED_METRIC, "action", "deleted", "channel", current.channel().name())
        .increment();
  }

  @Transactional(readOnly = true)
  public TestResult testConnection(UUID tenantId, UUID actorId, String channelRaw, String urlRaw) {
    NotificationChannel channel = parseChatChannel(channelRaw);
    String url = validateWebhookUrl(channel, urlRaw);
    return runProbe(tenantId, actorId, channel, url);
  }

  @Transactional(readOnly = true)
  public TestResult testDestination(UUID tenantId, UUID actorId, UUID id) {
    ChatDestination destination = require(tenantId, id);
    String url = validateWebhookUrl(destination.channel(), destination.webhookUrl());
    return runProbe(tenantId, actorId, destination.channel(), url);
  }

  private TestResult runProbe(
      UUID tenantId, UUID actorId, NotificationChannel channel, String url) {
    enforceProbeLimit(tenantId, actorId);
    int status;
    try {
      status = probe.probe(url);
    } catch (RuntimeException ex) {
      status = 0;
    }
    boolean ok = status >= 200 && status < 300;
    String detail =
        ok ? "Connection succeeded." : "Webhook connection failed (HTTP " + status + ").";
    auditText(tenantId, actorId, TESTED_ACTION, channel + ":" + mask(url) + ":" + ok);
    meterRegistry
        .counter(PROBE_METRIC, "channel", channel.name(), "result", ok ? "ok" : "failed")
        .increment();
    return new TestResult(ok, detail);
  }

  private void enforceProbeLimit(UUID tenantId, UUID actorId) {
    Instant now = clock.instant();
    Instant cutoff = now.minusSeconds(60);
    String key = tenantId + ":" + actorId;
    Deque<Instant> window = probes.computeIfAbsent(key, ignored -> new ArrayDeque<>());
    synchronized (window) {
      while (!window.isEmpty() && window.peekFirst().isBefore(cutoff)) {
        window.pollFirst();
      }
      if (window.size() >= PROBE_LIMIT_PER_MINUTE) {
        throw new AwapException(
            ErrorCode.QUOTA_EXCEEDED,
            HttpStatus.TOO_MANY_REQUESTS,
            "Too many chat destination tests; retry later.");
      }
      window.addLast(now);
    }
  }

  private ChatDestination require(UUID tenantId, UUID id) {
    return repository
        .findByIdAndTenantId(id, tenantId)
        .orElseThrow(() -> AwapException.notFound("Chat destination not found."));
  }

  static NotificationChannel parseChatChannel(String raw) {
    if (raw == null || raw.isBlank()) {
      throw AwapException.validation("channel is required.");
    }
    try {
      NotificationChannel channel =
          NotificationChannel.valueOf(raw.trim().toUpperCase(Locale.ROOT));
      if (!CHAT_CHANNELS.contains(channel)) {
        throw AwapException.validation("channel must be SLACK or TEAMS.");
      }
      return channel;
    } catch (IllegalArgumentException ex) {
      throw AwapException.validation("channel must be SLACK or TEAMS.");
    }
  }

  private static String validateName(String raw) {
    if (raw == null || raw.isBlank()) {
      throw AwapException.validation("name is required.");
    }
    String name = raw.trim();
    if (name.length() > 120) {
      throw AwapException.validation("name is too long.");
    }
    return name;
  }

  private static Set<String> parseTestHosts(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    java.util.Set<String> hosts = new java.util.HashSet<>();
    for (String host : raw.split(",")) {
      if (host != null && !host.isBlank()) {
        hosts.add(host.trim().toLowerCase(Locale.ROOT));
      }
    }
    return Set.copyOf(hosts);
  }

  String validateWebhookUrl(NotificationChannel channel, String raw) {
    if (raw == null || raw.isBlank()) {
      throw AwapException.validation("webhookUrl is required.");
    }
    String url = raw.trim();
    if (url.length() > 2048) {
      throw AwapException.validation("webhookUrl is too long.");
    }
    URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException ex) {
      throw AwapException.validation("webhookUrl is not a valid URL.");
    }
    String host = uri.getHost();
    String lowerHost = host == null ? "" : host.toLowerCase(Locale.ROOT);
    boolean productionAllowed =
        NotificationRecipients.isAllowedWebhookUrl(url, ALLOWED_HOSTS.get(channel))
            && host != null
            && !host.matches("^[0-9.]+$");
    boolean testAllowed =
        testHttpHosts.contains(lowerHost)
            && ("https".equalsIgnoreCase(uri.getScheme())
                || "http".equalsIgnoreCase(uri.getScheme()))
            && uri.getRawUserInfo() == null
            && uri.getPath() != null
            && !uri.getPath().isBlank();
    if (!productionAllowed && !testAllowed) {
      throw AwapException.validation("webhookUrl is not allowed for " + channel + ".");
    }
    return url;
  }

  public static String mask(String url) {
    try {
      URI uri = URI.create(url);
      String host = uri.getHost();
      return host == null ? "***" : uri.getScheme() + "://" + host + "/***";
    } catch (IllegalArgumentException ex) {
      return "***";
    }
  }

  private void audit(UUID tenantId, UUID actorId, String action, ChatDestination destination) {
    auditText(
        tenantId,
        actorId,
        action,
        destination.channel() + ":" + destination.name() + ":" + mask(destination.webhookUrl()));
  }

  private void auditText(UUID tenantId, UUID actorId, String action, String value) {
    auditRepository.save(
        new OrganizationAuditEvent(
            tenantId, AUDIT_ENTITY_TYPE, tenantId, action, null, value, actorId));
  }

  public record TestResult(boolean ok, String detail) {}
}
