package com.awap.identity.race;

import static org.assertj.core.api.Assertions.assertThat;

import com.awap.common.api.AwapException;
import com.awap.engine.application.WorkflowStartIdempotency;
import com.awap.engine.application.WorkflowStartResult;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.identity.IdentityApplication;
import com.awap.identity.domain.IdempotencyRecord;
import com.awap.identity.infrastructure.IdempotencyRecordRepository;
import com.awap.workflow.domain.WorkflowDefinition;
import com.awap.workflow.infrastructure.WorkflowDefinitionRepository;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Proves the database unique constraint blocks one of two concurrent duplicate inserts, and that
 * the workflow-start race resolves without a server error: the loser replays the winner on a
 * matching payload and is rejected with a conflict otherwise (issue #411).
 */
@SpringBootTest(classes = IdentityApplication.class)
@Testcontainers(disabledWithoutDocker = true)
class IdempotencyRaceConditionITest {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  @DynamicPropertySource
  static void configureDatabase(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    registry.add("spring.flyway.enabled", () -> "true");
    registry.add("spring.flyway.user", POSTGRES::getUsername);
    registry.add("spring.flyway.password", POSTGRES::getPassword);
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
  }

  @Autowired private IdempotencyRecordRepository repository;
  @Autowired private WorkflowStartIdempotency idempotency;
  @Autowired private WorkflowDefinitionRepository definitionRepository;
  @Autowired private WorkflowInstanceRepository instanceRepository;

  @Test
  void concurrentSameKeyOneMustFailWithUniqueConstraint() throws InterruptedException {
    int threadCount = 2;
    ExecutorService pool = Executors.newFixedThreadPool(threadCount);
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch endGate = new CountDownLatch(threadCount);
    var success = new java.util.concurrent.atomic.AtomicInteger();
    var failure = new java.util.concurrent.atomic.AtomicInteger();

    UUID tenantId = UUID.randomUUID();
    String key = "req_" + System.currentTimeMillis();

    for (int i = 0; i < threadCount; i++) {
      pool.submit(
          () -> {
            try {
              startGate.await();
              repository.saveAndFlush(new IdempotencyRecord(tenantId, key));
              success.incrementAndGet();
            } catch (DataIntegrityViolationException ex) {
              failure.incrementAndGet();
            } catch (Exception ex) {
              // unexpected infrastructure error
            } finally {
              endGate.countDown();
            }
          });
    }

    startGate.countDown();
    endGate.await();
    pool.shutdown();

    assertThat(success.get()).isEqualTo(1);
    assertThat(failure.get()).isEqualTo(1);
  }

  @Test
  void concurrentSameKeySamePayloadResolvesToOneInstanceWithoutServerError() throws Exception {
    int threadCount = 10;
    UUID tenantId = UUID.randomUUID();
    WorkflowDefinition definition = publishedDefinition(tenantId);
    ExecutorService pool = Executors.newFixedThreadPool(threadCount);
    CountDownLatch gate = new CountDownLatch(1);
    List<Future<WorkflowStartResult>> futures = new ArrayList<>();
    for (int i = 0; i < threadCount; i++) {
      futures.add(
          pool.submit(
              () -> {
                gate.await(30, TimeUnit.SECONDS);
                return idempotency.insertOrReplay(
                    tenantId,
                    new StartWorkflowRequest(definition.getId(), "race-key", "{}"),
                    definition);
              }));
    }

    gate.countDown();
    Set<UUID> instanceIds = new HashSet<>();
    int created = 0;
    int replayed = 0;
    for (Future<WorkflowStartResult> future : futures) {
      WorkflowStartResult result = future.get(30, TimeUnit.SECONDS);
      instanceIds.add(result.instance().id());
      if (result.replayed()) {
        replayed++;
      } else {
        created++;
      }
    }
    pool.shutdown();

    assertThat(created).isEqualTo(1);
    assertThat(replayed).isEqualTo(threadCount - 1);
    assertThat(instanceIds).hasSize(1);
    assertThat(instanceRepository.countByTenantIdAndDeletedFalse(tenantId)).isEqualTo(1);
  }

  @Test
  void concurrentSameKeyDifferentPayloadRejectsTheLoserWithAConflict() throws Exception {
    int threadCount = 2;
    UUID tenantId = UUID.randomUUID();
    WorkflowDefinition definition = publishedDefinition(tenantId);
    ExecutorService pool = Executors.newFixedThreadPool(threadCount);
    CountDownLatch gate = new CountDownLatch(1);
    String[] payloads = {"{\"a\":1}", "{\"b\":2}"};
    List<Future<String>> futures = new ArrayList<>();
    for (int i = 0; i < threadCount; i++) {
      String context = payloads[i];
      futures.add(
          pool.submit(
              () -> {
                gate.await(30, TimeUnit.SECONDS);
                try {
                  WorkflowStartResult result =
                      idempotency.insertOrReplay(
                          tenantId,
                          new StartWorkflowRequest(definition.getId(), "race-key", context),
                          definition);
                  return "created:" + result.instance().id();
                } catch (AwapException ex) {
                  return "conflict:" + ex.status().value();
                }
              }));
    }

    gate.countDown();
    List<String> outcomes = new ArrayList<>();
    for (Future<String> future : futures) {
      outcomes.add(future.get(30, TimeUnit.SECONDS));
    }
    pool.shutdown();

    assertThat(outcomes).filteredOn(outcome -> outcome.startsWith("created:")).hasSize(1);
    assertThat(outcomes).contains("conflict:409");
    assertThat(instanceRepository.countByTenantIdAndDeletedFalse(tenantId)).isEqualTo(1);
  }

  private WorkflowDefinition publishedDefinition(UUID tenantId) {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Approval flow", null);
    definition.publish(1);
    return definitionRepository.saveAndFlush(definition);
  }
}
