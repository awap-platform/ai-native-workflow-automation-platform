package com.awap.identity.infrastructure.security;

import jakarta.annotation.PostConstruct;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Refuses to start when the {@code dev} profile is active outside a local environment and the JWT
 * signing key is one of the known development placeholders (issue #419).
 *
 * <p>The guard exists because activating {@code dev} in a deployed environment would otherwise turn
 * a committed placeholder into a production signing key. It reads the resolved property through
 * {@link Environment} so a value supplied by Vault or a secret manager is seen exactly as the
 * application sees it.
 */
@Component
@EnableConfigurationProperties(EnvironmentProperties.class)
public class DevSecretGuard {

  static final Set<String> KNOWN_DEV_SECRETS =
      Set.of(
          "dev-only-local-secret-change-me-0123456789abcdef",
          "dev-only-secret-0123456789abcdef0123456789abcdef");

  private final Environment environment;
  private final EnvironmentProperties properties;

  public DevSecretGuard(Environment environment, EnvironmentProperties properties) {
    this.environment = environment;
    this.properties = properties;
  }

  @PostConstruct
  void validate() {
    if (!hasDevProfile() || isLocal()) {
      return;
    }
    String secret = environment.getProperty("awap.security.jwt.secret", "");
    if (KNOWN_DEV_SECRETS.contains(secret)) {
      throw new IllegalStateException(
          "Refusing to start: the dev profile is active outside the local environment with the "
              + "known development JWT secret. Set JWT_SECRET from Vault or a secret manager.");
    }
  }

  private boolean hasDevProfile() {
    StringBuilder profiles = new StringBuilder();
    for (String profile : environment.getActiveProfiles()) {
      profiles.append(profile).append(',');
    }
    profiles.append(environment.getProperty("spring.profiles.active", ""));
    for (String profile : profiles.toString().split(",")) {
      if (profile.trim().equalsIgnoreCase("dev")) {
        return true;
      }
    }
    return false;
  }

  private boolean isLocal() {
    return properties.environment().toLowerCase(Locale.ROOT).equals("local");
  }
}
