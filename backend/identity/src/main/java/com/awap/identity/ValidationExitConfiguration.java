package com.awap.identity;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Exits the {@code validate} profile right after context startup (issue 748).
 *
 * <p>The restore drill runs the backend with {@code SPRING_PROFILES_ACTIVE=validate} to execute
 * Flyway validation against the restored database without starting a web server. Without this
 * runner the scheduled jobs keep the JVM alive forever after a successful validation, so the drill
 * appears to hang; a failed Flyway validation still aborts context refresh before the runner and
 * exits non-zero.
 */
@Configuration
@Profile("validate")
public class ValidationExitConfiguration {

  @Bean
  ApplicationRunner validationExitRunner(ConfigurableApplicationContext context) {
    return args -> context.close();
  }
}
