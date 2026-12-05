package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.identity.domain.PasswordHistoryEntry;
import com.awap.identity.domain.PasswordPolicy;
import com.awap.identity.infrastructure.PasswordHistoryRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Password history storage and pruning (issue #422). */
@ExtendWith(MockitoExtension.class)
class PasswordHistoryServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID USER = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

  @Mock private PasswordHistoryRepository repository;

  private PasswordHistoryService service;

  @BeforeEach
  void setUp() {
    service = new PasswordHistoryService(repository, Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static PasswordHistoryEntry entry(String hash) {
    return new PasswordHistoryEntry(TENANT, USER, hash, NOW);
  }

  @Test
  void returnsTheRecentHashesNewestFirst() {
    when(repository.findByTenantIdAndUserIdOrderByCreatedAtDesc(TENANT, USER))
        .thenReturn(List.of(entry("new"), entry("old")));

    assertThat(service.recentHashes(TENANT, USER)).containsExactly("new", "old");
  }

  @Test
  void returnsNothingWithoutATenantOrUser() {
    assertThat(service.recentHashes(null, USER)).isEmpty();
    assertThat(service.recentHashes(TENANT, null)).isEmpty();
    verify(repository, never()).findByTenantIdAndUserIdOrderByCreatedAtDesc(any(), any());
  }

  @Test
  void recordsTheHashAndPrunesEverythingBeyondTheDepth() {
    List<PasswordHistoryEntry> stored = new ArrayList<>();
    for (int index = 0; index < PasswordPolicy.HISTORY_DEPTH + 2; index++) {
      stored.add(entry("hash-" + index));
    }
    when(repository.findByTenantIdAndUserIdOrderByCreatedAtDesc(TENANT, USER)).thenReturn(stored);

    service.record(TENANT, USER, "{argon2}new");

    verify(repository).save(any(PasswordHistoryEntry.class));
    verify(repository).deleteByTenantIdAndUserIdAndIdIn(any(), any(), anyList());
  }

  @Test
  void doesNotPruneWhenTheHistoryIsWithinTheDepth() {
    when(repository.findByTenantIdAndUserIdOrderByCreatedAtDesc(TENANT, USER))
        .thenReturn(List.of(entry("only")));

    service.record(TENANT, USER, "{argon2}new");

    verify(repository, never()).deleteByTenantIdAndUserIdAndIdIn(any(), any(), anyList());
  }
}
