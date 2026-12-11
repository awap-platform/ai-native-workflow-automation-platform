package com.awap.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Readiness with the optional integrations switched off (issue 527).
 *
 * <p>{@code validate-group-membership} stays false so a stack without Kafka, Redis or the AI layer
 * still starts. The trade-off must be a documented subset rather than an unchecked dependency: the
 * reporter names the contributors that did not resolve, and the members that did resolve are the
 * ones the aggregate actually checks.
 */
@SpringBootTest(
    properties = {
      "management.endpoint.health.group.readiness.include=db,redis,kafka,outboxRelay,aiLayer",
      "management.endpoint.health.validate-group-membership=false",
      "management.health.kafka.enabled=false",
      "management.health.redis.enabled=false"
    })
class ReadinessGroupDegradationITest {

  @Autowired private ReadinessGroupReporter reporter;

  @Test
  void disabledIntegrationsDegradeToTheDocumentedSubset() {
    ReadinessGroupReporter.Membership membership = reporter.resolve();

    assertThat(membership.resolved())
        .as("the database and the outbox relay are the members that must always be checked")
        .containsExactly("db", "outboxRelay");
    assertThat(membership.unresolved())
        .as("the missing contributors are named so an operator can tell them from a typo")
        .containsExactly("redis", "kafka", "aiLayer");
    assertThat(membership.complete()).isFalse();
  }
}
