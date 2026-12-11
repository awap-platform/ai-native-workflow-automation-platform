package com.awap.identity.infrastructure;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.health.registry.HealthContributorRegistry;
import org.springframework.stereotype.Component;

/**
 * Makes the readiness health group observable at startup (issue 527).
 *
 * <p>The group must not break startup when an optional integration is absent, so {@code
 * management.endpoint.health.validate-group-membership} stays {@code false}. The trade-off is that a
 * misspelled or renamed contributor is silently ignored as well: readiness reports UP while the
 * dependency that disappeared is unchecked. This reporter resolves every configured name against the
 * live {@link HealthContributorRegistry} and logs the memberships that exist and the ones that do
 * not, so the gap is visible in the startup log and can be asserted by a test.
 *
 * <p>Resolution never throws: a registry that cannot answer counts as an unresolved name, because a
 * health report must remain available.
 */
@Component
public class ReadinessGroupReporter implements ApplicationRunner {

  /** The readiness group definition this reporter inspects. */
  static final String GROUP_PROPERTY = "management.endpoint.health.group.readiness.include";

  private static final Logger log = LoggerFactory.getLogger(ReadinessGroupReporter.class);

  private final HealthContributorRegistry registry;
  private final List<String> configured;

  public ReadinessGroupReporter(
      HealthContributorRegistry registry,
      @Value("${" + GROUP_PROPERTY + ":}") String include) {
    this.registry = registry;
    this.configured = parse(include);
  }

  /** Splits the comma-separated include list, ignoring blanks and stray separators. */
  public static List<String> parse(String include) {
    if (include == null || include.isBlank()) {
      return List.of();
    }
    return Arrays.stream(include.split(","))
        .map(String::trim)
        .filter(name -> !name.isEmpty())
        .toList();
  }

  /** Resolves every configured name against the live registry. */
  public Membership resolve() {
    return resolve(configured, registry);
  }

  static Membership resolve(List<String> names, HealthContributorRegistry registry) {
    List<String> resolved = new ArrayList<>();
    List<String> unresolved = new ArrayList<>();
    for (String name : names) {
      if (isRegistered(name, registry)) {
        resolved.add(name);
      } else {
        unresolved.add(name);
      }
    }
    return new Membership(List.copyOf(resolved), List.copyOf(unresolved));
  }

  private static boolean isRegistered(String name, HealthContributorRegistry registry) {
    try {
      return registry.getContributor(name) != null;
    } catch (RuntimeException ex) {
      // An unresolvable registry entry is reported as unresolved, never as a startup failure.
      return false;
    }
  }

  @Override
  public void run(ApplicationArguments args) {
    Membership membership = resolve();
    if (membership.complete()) {
      log.info(
          "Readiness health group resolved all {} contributor(s): {}",
          membership.resolved().size(),
          membership.resolved());
    } else {
      log.warn(
          "Readiness health group resolved {} of {} contributor(s): {}; unresolved (optional integration"
              + " disabled or misspelled): {}",
          membership.resolved().size(),
          membership.resolved().size() + membership.unresolved().size(),
          membership.resolved(),
          membership.unresolved());
    }
  }

  /** The names the readiness group asks for, split by whether the registry knows them. */
  public record Membership(List<String> resolved, List<String> unresolved) {

    /** True when every configured contributor exists. */
    public boolean complete() {
      return unresolved.isEmpty();
    }
  }
}
