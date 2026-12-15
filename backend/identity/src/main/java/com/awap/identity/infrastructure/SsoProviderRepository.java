package com.awap.identity.infrastructure;

import com.awap.identity.domain.SsoProvider;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** Tenant-scoped access to SSO provider configuration. */
public interface SsoProviderRepository extends JpaRepository<SsoProvider, UUID> {

  List<SsoProvider> findByTenantIdAndDeletedFalseOrderByDisplayNameAsc(UUID tenantId);

  List<SsoProvider> findByTenantIdAndEnabledTrueAndDeletedFalseOrderByDisplayNameAsc(UUID tenantId);

  Optional<SsoProvider> findByIdAndTenantIdAndDeletedFalse(UUID id, UUID tenantId);

  boolean existsByTenantIdAndDisplayNameIgnoreCaseAndDeletedFalse(UUID tenantId, String name);
}
