package com.awap.identity.infrastructure;

import com.awap.identity.domain.TenantVerificationToken;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Verification-token persistence plus the RLS-bypassing helpers used before login (issue #424). */
public interface TenantVerificationTokenRepository
    extends JpaRepository<TenantVerificationToken, UUID> {

  Optional<TenantVerificationToken> findByTokenHash(String tokenHash);

  @Query(
      value = "SELECT * FROM awap_find_tenant_verification_token(:tokenHash)",
      nativeQuery = true)
  Optional<TenantVerificationToken> findByTokenHashRls(@Param("tokenHash") String tokenHash);

  /** Single-use consumption; {@code false} means another request already used it. */
  @Query(value = "SELECT awap_consume_tenant_verification_token(:id, :now)", nativeQuery = true)
  boolean consume(@Param("id") UUID id, @Param("now") Instant now);

  /** Flips a pending tenant to ACTIVE exactly once. */
  @Query(value = "SELECT awap_activate_tenant(:tenantId, :now)", nativeQuery = true)
  boolean activateTenant(@Param("tenantId") UUID tenantId, @Param("now") Instant now);

  /** Writes an immutable audit row without a tenant context. */
  @Query(
      value = "SELECT awap_record_tenant_signup_audit(:tenantId, :action, :detail)",
      nativeQuery = true)
  void recordSignupAudit(
      @Param("tenantId") UUID tenantId,
      @Param("action") String action,
      @Param("detail") String detail);
}
