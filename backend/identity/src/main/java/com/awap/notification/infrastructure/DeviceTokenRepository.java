package com.awap.notification.infrastructure;

import com.awap.notification.domain.DeviceToken;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface DeviceTokenRepository extends JpaRepository<DeviceToken, UUID> {

  Optional<DeviceToken> findByTenantIdAndTokenHash(UUID tenantId, String tokenHash);

  Optional<DeviceToken> findByIdAndTenantIdAndUserId(UUID id, UUID tenantId, UUID userId);

  List<DeviceToken> findByTenantIdAndUserIdAndRevokedAtIsNullOrderByLastSeenAtDesc(
      UUID tenantId, UUID userId);

  long countByTenantIdAndUserIdAndRevokedAtIsNull(UUID tenantId, UUID userId);

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "update DeviceToken t set t.revokedAt = :now"
          + " where t.tenantId = :tenantId and t.userId = :userId and t.revokedAt is null")
  int revokeAllForUser(
      @Param("tenantId") UUID tenantId, @Param("userId") UUID userId, @Param("now") Instant now);
}
