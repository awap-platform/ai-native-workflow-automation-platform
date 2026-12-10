package com.awap.identity.infrastructure;

import com.awap.identity.domain.RefreshToken;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RefreshTokenRepository extends JpaRepository<RefreshToken, UUID> {

  Optional<RefreshToken> findByTokenHash(String tokenHash);

  /** RLS-bypassing lookup used by the pre-auth refresh/logout paths (issue #423). */
  @Query(value = "SELECT * FROM awap_find_refresh_token(:tokenHash)", nativeQuery = true)
  Optional<RefreshToken> findByTokenHashRls(String tokenHash);

  /**
   * Atomically retires one token and records its replacement (issue #423).
   *
   * <p>{@code false} means another request already rotated the token (or it expired); the caller
   * then treats the presentation as a reuse attempt.
   */
  @Query(
      value = "SELECT awap_claim_refresh_token(:id, :replacementId, :replacedAt)",
      nativeQuery = true)
  boolean claimRotation(
      @Param("id") UUID id,
      @Param("replacementId") UUID replacementId,
      @Param("replacedAt") Instant replacedAt);

  /**
   * Revokes every still-active token of a family and optionally flags it as compromised.
   *
   * @return the number of tokens that were revoked
   */
  @Query(value = "SELECT awap_revoke_refresh_family(:familyId, :markReuse)", nativeQuery = true)
  int revokeFamily(@Param("familyId") UUID familyId, @Param("markReuse") boolean markReuse);

  /**
   * Every token of the family that remembers an access token (issue 523), so a compromise can
   * denylist the ones that still have lifetime left. RLS-bypassing like the other pre-auth helpers:
   * the reuse and logout paths have no tenant context.
   */
  @Query(
      value = "SELECT * FROM awap_find_refresh_family_access_tokens(:familyId)",
      nativeQuery = true)
  List<RefreshToken> findFamilyAccessTokens(@Param("familyId") UUID familyId);
}
