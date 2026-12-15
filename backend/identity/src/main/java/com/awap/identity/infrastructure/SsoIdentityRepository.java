package com.awap.identity.infrastructure;

import com.awap.identity.domain.SsoIdentity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** Federated identity links between IdP subjects and local users. */
public interface SsoIdentityRepository extends JpaRepository<SsoIdentity, UUID> {

  Optional<SsoIdentity> findByProviderIdAndExternalSubject(UUID providerId, String externalSubject);

  List<SsoIdentity> findByTenantIdAndUserId(UUID tenantId, UUID userId);

  boolean existsByProviderIdAndUserId(UUID providerId, UUID userId);
}
