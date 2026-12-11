package com.awap.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthContributor;
import org.springframework.boot.health.contributor.HealthContributors;
import org.springframework.boot.health.registry.HealthContributorRegistry;

/** Unit coverage for the readiness group membership reporter (issue 527). */
class ReadinessGroupReporterTest {

  private static final HealthContributor NOOP =
      new AbstractHealthIndicator() {
        @Override
        protected void doHealthCheck(Health.Builder builder) {
          builder.up();
        }
      };

  /** A registry backed by a map, so the membership logic is exercised without a context. */
  private static HealthContributorRegistry registryOf(String... names) {
    Map<String, HealthContributor> contributors = new LinkedHashMap<>();
    for (String name : names) {
      contributors.put(name, NOOP);
    }
    return new HealthContributorRegistry() {
      @Override
      public void registerContributor(String name, HealthContributor contributor) {
        contributors.put(name, contributor);
      }

      @Override
      public HealthContributor unregisterContributor(String name) {
        return contributors.remove(name);
      }

      @Override
      public HealthContributor getContributor(String name) {
        return contributors.get(name);
      }

      @Override
      public Stream<HealthContributors.Entry> stream() {
        return contributors.entrySet().stream()
            .map(entry -> new HealthContributors.Entry(entry.getKey(), entry.getValue()));
      }
    };
  }

  /** A registry that cannot answer, standing in for a broken contributor factory. */
  private static HealthContributorRegistry brokenRegistry() {
    return new HealthContributorRegistry() {
      @Override
      public void registerContributor(String name, HealthContributor contributor) {
        throw new UnsupportedOperationException();
      }

      @Override
      public HealthContributor unregisterContributor(String name) {
        throw new UnsupportedOperationException();
      }

      @Override
      public HealthContributor getContributor(String name) {
        throw new IllegalStateException("contributor factory failed for " + name);
      }

      @Override
      public Stream<HealthContributors.Entry> stream() {
        throw new IllegalStateException("registry is unavailable");
      }
    };
  }

  @Test
  void parsesTheCommaSeparatedGroupListAndIgnoresBlanks() {
    assertThat(ReadinessGroupReporter.parse("db, redis ,kafka,,outboxRelay , aiLayer"))
        .containsExactly("db", "redis", "kafka", "outboxRelay", "aiLayer");
    assertThat(ReadinessGroupReporter.parse("db")).containsExactly("db");
    assertThat(ReadinessGroupReporter.parse(" ")).isEmpty();
    assertThat(ReadinessGroupReporter.parse(null)).isEmpty();
    assertThat(ReadinessGroupReporter.parse(",,,")).isEmpty();
  }

  @Test
  void resolvesEveryMemberOfTheReadinessGroup() {
    ReadinessGroupReporter reporter =
        new ReadinessGroupReporter(
            registryOf("db", "redis", "kafka", "outboxRelay"),
            "db,redis,kafka,outboxRelay,aiLayer");

    ReadinessGroupReporter.Membership membership = reporter.resolve();

    assertThat(membership.resolved()).containsExactly("db", "redis", "kafka", "outboxRelay");
    assertThat(membership.unresolved()).containsExactly("aiLayer");
    assertThat(membership.complete()).isFalse();
  }

  @Test
  void aMisspelledMemberIsReportedInsteadOfIgnored() {
    ReadinessGroupReporter reporter =
        new ReadinessGroupReporter(
            registryOf("db", "redis", "kafka", "outboxRelay"), "db,outboxRelai");

    ReadinessGroupReporter.Membership membership = reporter.resolve();

    assertThat(membership.resolved()).containsExactly("db");
    assertThat(membership.unresolved()).containsExactly("outboxRelai");
  }

  @Test
  void aCompleteGroupIsComplete() {
    ReadinessGroupReporter reporter =
        new ReadinessGroupReporter(registryOf("db", "redis"), "db,redis");

    ReadinessGroupReporter.Membership membership = reporter.resolve();

    assertThat(membership.unresolved()).isEmpty();
    assertThat(membership.complete()).isTrue();
  }

  @Test
  void aRegistryThatThrowsIsAnUnresolvedMemberNotAStartupFailure() {
    ReadinessGroupReporter reporter = new ReadinessGroupReporter(brokenRegistry(), "db,kafka");

    ReadinessGroupReporter.Membership membership = reporter.resolve();

    assertThat(membership.resolved()).isEmpty();
    assertThat(membership.unresolved()).containsExactly("db", "kafka");
  }

  @Test
  void theStartupLogRunsForBothTheCompleteAndTheDegradedGroup() {
    // The runner only writes a log line; invoking it proves both branches execute with a live
    // shape.
    new ReadinessGroupReporter(registryOf("db"), "db").run(null);
    new ReadinessGroupReporter(registryOf("db"), "db,aiLayer").run(null);
    new ReadinessGroupReporter(registryOf("db"), "").run(null);
  }
}
