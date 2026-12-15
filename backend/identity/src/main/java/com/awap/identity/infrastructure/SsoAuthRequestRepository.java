package com.awap.identity.infrastructure;

import com.awap.identity.domain.SsoAuthRequest;
import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** One-time SSO authorization state; consumption is a conditional single-row update. */
public interface SsoAuthRequestRepository extends JpaRepository<SsoAuthRequest, String> {

  @Modifying
  @Query(
      "UPDATE SsoAuthRequest r SET r.consumed = true "
          + "WHERE r.stateHash = :stateHash AND r.consumed = false AND r.expiresAt > :now")
  int consume(@Param("stateHash") String stateHash, @Param("now") Instant now);

  long deleteByExpiresAtBefore(Instant cutoff);
}
