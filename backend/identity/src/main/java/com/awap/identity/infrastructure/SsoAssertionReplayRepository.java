package com.awap.identity.infrastructure;

import com.awap.identity.domain.SsoAssertionReplay;
import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Platform-wide SAML assertion replay guard. Insert is a native INSERT so a duplicate fails. */
public interface SsoAssertionReplayRepository extends JpaRepository<SsoAssertionReplay, String> {

  @Modifying
  @Query(
      value =
          "INSERT INTO sso_assertion_replays (assertion_id, expires_at) VALUES (:assertionId, :expiresAt)",
      nativeQuery = true)
  void insertReplay(
      @Param("assertionId") String assertionId, @Param("expiresAt") Instant expiresAt);

  long deleteByExpiresAtBefore(Instant cutoff);
}
