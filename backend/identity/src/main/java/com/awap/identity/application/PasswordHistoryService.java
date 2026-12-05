package com.awap.identity.application;

import com.awap.identity.domain.PasswordHistoryEntry;
import com.awap.identity.domain.PasswordPolicy;
import com.awap.identity.infrastructure.PasswordHistoryRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reads and writes the password history used by the reuse rule (issue #422).
 *
 * <p>Only hashes are stored. The table is pruned to the last {@link PasswordPolicy#HISTORY_DEPTH}
 * rows per account on every write, so history cannot grow without bound.
 */
@Service
public class PasswordHistoryService {

  private final PasswordHistoryRepository repository;
  private final Clock clock;

  @Autowired
  public PasswordHistoryService(PasswordHistoryRepository repository) {
    this(repository, Clock.systemUTC());
  }

  PasswordHistoryService(PasswordHistoryRepository repository, Clock clock) {
    this.repository = repository;
    this.clock = clock;
  }

  /** Hashes of the account's most recent passwords, newest first. */
  @Transactional(readOnly = true)
  public List<String> recentHashes(UUID tenantId, UUID userId) {
    if (tenantId == null || userId == null) {
      return List.of();
    }
    return repository.findByTenantIdAndUserIdOrderByCreatedAtDesc(tenantId, userId).stream()
        .limit(PasswordPolicy.HISTORY_DEPTH)
        .map(PasswordHistoryEntry::getPasswordHash)
        .toList();
  }

  /** Stores a new password hash and prunes everything older than the configured depth. */
  @Transactional
  public void record(UUID tenantId, UUID userId, String passwordHash) {
    Instant now = clock.instant();
    repository.save(new PasswordHistoryEntry(tenantId, userId, passwordHash, now));
    List<PasswordHistoryEntry> entries =
        repository.findByTenantIdAndUserIdOrderByCreatedAtDesc(tenantId, userId);
    if (entries.size() > PasswordPolicy.HISTORY_DEPTH) {
      List<UUID> stale = new ArrayList<>();
      for (PasswordHistoryEntry entry :
          entries.subList(PasswordPolicy.HISTORY_DEPTH, entries.size())) {
        stale.add(entry.getId());
      }
      repository.deleteByTenantIdAndUserIdAndIdIn(tenantId, userId, stale);
    }
  }
}
