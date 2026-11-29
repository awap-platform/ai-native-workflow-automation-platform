package com.awap.identity.infrastructure.security;

import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Refuses to start a multi-replica deployment with a per-instance auth limit (issue #404).
 * Production and staging must use the Redis-backed counter so the brute-force budget is global.
 */
@Component
public class AuthRateLimitConfigGuard {

  public AuthRateLimitConfigGuard(
      Environment environment, @Value("${awap.auth-rate-limit.redis:false}") boolean redisEnabled) {
    boolean multiReplicaProfile =
        Arrays.stream(environment.getActiveProfiles())
            .anyMatch(profile -> "prod".equals(profile) || "staging".equals(profile));
    if (multiReplicaProfile && !redisEnabled) {
      throw new IllegalStateException(
          "awap.auth-rate-limit.redis must be true in prod/staging: the per-IP and per-account"
              + " brute-force budgets must be shared across replicas.");
    }
  }
}
