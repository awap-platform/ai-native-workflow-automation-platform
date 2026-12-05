package com.awap.identity.infrastructure;

import com.awap.identity.domain.PasswordHistoryEntry;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** Tenant-scoped access to stored password hashes (issue #422). */
public interface PasswordHistoryRepository extends JpaRepository<PasswordHistoryEntry, UUID> {

  List<PasswordHistoryEntry> findByTenantIdAndUserIdOrderByCreatedAtDesc(
      UUID tenantId, UUID userId);

  long deleteByTenantIdAndUserIdAndIdIn(UUID tenantId, UUID userId, List<UUID> ids);
}
