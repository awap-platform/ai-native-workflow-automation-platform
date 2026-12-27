package com.awap.notification.application;

import com.awap.common.api.AwapException;
import com.awap.notification.domain.NotificationCategory;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationPreference;
import com.awap.notification.infrastructure.NotificationPreferenceRepository;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tenant notification channel preferences. Absent rows mean the documented default: EMAIL and WEB
 * are enabled for every category, all other channels are disabled. SECURITY is mandatory and can
 * never be disabled.
 */
@Service
public class NotificationPreferenceService {

  static final String AUDIT_ENTITY_TYPE = "NOTIFICATION_PREFERENCES";
  static final String AUDIT_ACTION = "NOTIFICATION_PREFERENCES_UPDATED";
  public static final String APPLIED_METRIC = "awap.notification.preferences.applied";

  private static final Map<NotificationCategory, Set<NotificationChannel>> DEFAULTS = defaultMap();
  private static final List<NotificationChannel> ALL_CHANNELS =
      List.of(NotificationChannel.values());

  private final NotificationPreferenceRepository repository;
  private final OrganizationAuditEventRepository auditRepository;
  private final MeterRegistry meterRegistry;
  private final Clock clock;
  private final ConcurrentHashMap<UUID, List<NotificationPreference>> cache =
      new ConcurrentHashMap<>();

  @Autowired
  public NotificationPreferenceService(
      NotificationPreferenceRepository repository,
      OrganizationAuditEventRepository auditRepository,
      MeterRegistry meterRegistry) {
    this(repository, auditRepository, meterRegistry, Clock.systemUTC());
  }

  public NotificationPreferenceService(
      NotificationPreferenceRepository repository,
      OrganizationAuditEventRepository auditRepository,
      MeterRegistry meterRegistry,
      Clock clock) {
    this.repository = repository;
    this.auditRepository = auditRepository;
    this.meterRegistry = meterRegistry;
    this.clock = clock;
  }

  private static Map<NotificationCategory, Set<NotificationChannel>> defaultMap() {
    EnumMap<NotificationCategory, Set<NotificationChannel>> map =
        new EnumMap<>(NotificationCategory.class);
    for (NotificationCategory category : NotificationCategory.values()) {
      map.put(category, EnumSet.of(NotificationChannel.EMAIL, NotificationChannel.WEB));
    }
    return map;
  }

  /** The documented defaults exposed by the API and used by the resolver. */
  public List<PreferenceEntry> defaults() {
    List<PreferenceEntry> entries = new ArrayList<>();
    for (NotificationCategory category : NotificationCategory.values()) {
      for (NotificationChannel channel : ALL_CHANNELS) {
        if (DEFAULTS.get(category).contains(channel)) {
          entries.add(new PreferenceEntry(category.name(), channel.name(), true));
        }
      }
    }
    return entries;
  }

  @Transactional(readOnly = true)
  public List<NotificationPreference> overrides(UUID tenantId) {
    return cache.computeIfAbsent(tenantId, id -> List.copyOf(repository.findByTenantId(id)));
  }

  /** Effective enabled channel set for one category, merging defaults with stored overrides. */
  @Transactional(readOnly = true)
  public Set<NotificationChannel> enabledChannels(UUID tenantId, NotificationCategory category) {
    EnumSet<NotificationChannel> enabled = EnumSet.copyOf(DEFAULTS.get(category));
    for (NotificationPreference preference : overrides(tenantId)) {
      if (preference.category() != category) {
        continue;
      }
      if (preference.enabled()) {
        enabled.add(preference.channel());
      } else {
        enabled.remove(preference.channel());
      }
    }
    if (category.mandatory() && enabled.isEmpty()) {
      enabled.add(NotificationChannel.EMAIL);
    }
    return enabled;
  }

  @Transactional
  public List<NotificationPreference> update(
      UUID tenantId, UUID actorId, List<PreferenceEntry> entries) {
    List<PreferenceEntry> normalized = entries == null ? List.of() : entries;
    if (normalized.isEmpty()) {
      throw AwapException.validation("preferences must not be empty.");
    }
    Instant now = clock.instant();
    List<NotificationPreference> rows = new ArrayList<>();
    Set<String> seen = new java.util.HashSet<>();
    for (PreferenceEntry entry : normalized) {
      if (entry == null) {
        throw AwapException.validation("preference entry is required.");
      }
      NotificationCategory category = NotificationCategory.parse(entry.category());
      NotificationChannel channel = parseChannel(entry.channel());
      if (category.mandatory() && !entry.enabled()) {
        throw AwapException.validation("Security notifications cannot be disabled.");
      }
      String key = category.name() + ":" + channel.name();
      if (!seen.add(key)) {
        throw AwapException.validation("Duplicate preference for " + key + ".");
      }
      rows.add(
          new NotificationPreference(
              UUID.randomUUID(), tenantId, null, category, channel, entry.enabled(), now));
    }
    repository.replaceForTenant(tenantId, rows, now);
    evictTenant(tenantId);
    auditRepository.save(
        new OrganizationAuditEvent(
            tenantId, AUDIT_ENTITY_TYPE, tenantId, AUDIT_ACTION, null, describe(rows), actorId));
    return rows;
  }

  /** Drops the cached preferences of a tenant; returns true when an entry was cached. */
  public boolean evictTenant(UUID tenantId) {
    return cache.remove(tenantId) != null;
  }

  private static NotificationChannel parseChannel(String raw) {
    if (raw == null || raw.isBlank()) {
      throw AwapException.validation("channel is required.");
    }
    try {
      return NotificationChannel.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw AwapException.validation("channel is not supported: " + raw);
    }
  }

  private static String describe(List<NotificationPreference> rows) {
    StringBuilder builder = new StringBuilder();
    for (NotificationPreference row : rows) {
      if (builder.length() > 0) {
        builder.append(',');
      }
      builder
          .append(row.category().name())
          .append(':')
          .append(row.channel().name())
          .append('=')
          .append(row.enabled());
    }
    return builder.toString();
  }

  /** API projection of one category/channel toggle. */
  public record PreferenceEntry(String category, String channel, boolean enabled) {}
}
