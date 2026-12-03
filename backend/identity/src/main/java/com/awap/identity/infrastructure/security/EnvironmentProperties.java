package com.awap.identity.infrastructure.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Deployment target marker bound from {@code awap.environment} (issue #419). Defaults to {@code
 * local} so an unconfigured development process does not look like a deployed environment.
 */
@ConfigurationProperties(prefix = "awap")
public record EnvironmentProperties(String environment) {

  public EnvironmentProperties {
    if (environment == null || environment.isBlank()) {
      environment = "local";
    }
  }
}
