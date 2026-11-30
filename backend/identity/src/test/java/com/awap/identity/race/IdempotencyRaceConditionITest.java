package com.awap.identity.race;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.engine.application.WorkflowEngineService;
import com.awap.engine.application.WorkflowStartResult;
import com.awap.engine.domain.WorkflowState;
import com.awap.engine.infrastructure.WorkflowInstanceRepository;
import com.awap.engine.interfaces.dto.StartWorkflowRequest;
import com.awap.identity.IdentityApplication;
import com.awap.identity.domain.IdempotencyRecord;
import com.awap.identity.infrastructure.IdempotencyRecordRepository;
import com.awap.usage.application.UsageMeteringService;
import com.awap.usage.domain.UsageMetric;
import com.awap.workflow.domain.NodeDefinition;
import com.awap.workflow.domain.NodeType;
import com.awap.workflow.domain.WorkflowDefinition;
import com.awap.workflow.domain.WorkflowStatus;
import com.awap.workflow.domain.WorkflowVersion;
import com.awap.workflow.infrastructure.NodeDefinitionRepository;
import com.awap.workflow.infrastructure.WorkflowDefinitionRepository;
import com.awap.workflow.infrastructure.WorkflowVersionRepository;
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
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * PostgreSQL integration proof for the idempotent workflow start. The race tests drive the real
 * {@link WorkflowEngineService#start} transaction (quota reservation, execution-context save,
 * CREATED→STARTED→RUNNING and the START node), not the idempotency helper in isolation (issue
 * #411).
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
  @Autowired private WorkflowEngineService engine;
  @Autowired private WorkflowDefinitionRepository definitionRepository;
  @Autowired private WorkflowVersionRepository versionRepository;
  @Autowired private NodeDefinitionRepository nodeDefinitionRepository;
  @Autowired private WorkflowInstanceRepository instanceRepository;

  @MockitoBean private UsageMeteringService usageMeteringService;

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
    StartWorkflowRequest request = new StartWorkflowRequest(definition.getId(), "race-key", "{}");
    ExecutorService pool = Executors.newFixedThreadPool(threadCount);
    CountDownLatch gate = new CountDownLatch(1);
    List<Future<WorkflowStartResult>> futures = new ArrayList<>();
    for (int i = 0; i < threadCount; i++) {
      futures.add(
          pool.submit(
              () -> {
                gate.await(30, TimeUnit.SECONDS);
                return engine.start(tenantId, request);
              }));
    }

    gate.countDown();
    Set<UUID> instanceIds = new HashSet<>();
    int created = 0;
    int replayed = 0;
    try {
      for (Future<WorkflowStartResult> future : futures) {
        WorkflowStartResult result = future.get(30, TimeUnit.SECONDS);
        instanceIds.add(result.instance().id());
        if (result.replayed()) {
          replayed++;
        } else {
          created++;
        }
      }
    } finally {
      pool.shutdownNow();
    }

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
                      engine.start(
                          tenantId,
                          new StartWorkflowRequest(definition.getId(), "race-key", context));
                  return "created:" + result.instance().id();
                } catch (AwapException ex) {
                  return "conflict:" + ex.status().value();
                }
              }));
    }

    gate.countDown();
    List<String> outcomes = new ArrayList<>();
    try {
      for (Future<String> future : futures) {
        outcomes.add(future.get(30, TimeUnit.SECONDS));
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(outcomes).filteredOn(outcome -> outcome.startsWith("created:")).hasSize(1);
    assertThat(outcomes).contains("conflict:409");
    assertThat(instanceRepository.countByTenantIdAndDeletedFalse(tenantId)).isEqualTo(1);
  }

  @Test
  void postInsertQuotaFailureRollsBackAndDoesNotPoisonTheKey() {
    UUID tenantId = UUID.randomUUID();
    WorkflowDefinition definition = publishedDefinition(tenantId);
    StartWorkflowRequest request =
        new StartWorkflowRequest(definition.getId(), "quota-retry-key", "{}");

    // The first attempt inserts the CREATED row, then the quota reservation fails. The insert must
    // roll back with the caller's transaction, leaving no orphan row behind.
    doThrow(
            new AwapException(
                ErrorCode.QUOTA_EXCEEDED,
                HttpStatus.TOO_MANY_REQUESTS,
                "Daily quota of 1 workflow_executions exceeded."))
        .doNothing()
        .when(usageMeteringService)
        .reserve(eq(tenantId), eq(UsageMetric.WORKFLOW_EXECUTION), eq(1L), anyString());

    assertThatThrownBy(() -> engine.start(tenantId, request))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> assertThat(ex.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
    assertThat(instanceRepository.findByTenantIdAndIdempotencyKey(tenantId, "quota-retry-key"))
        .isEmpty();

    // The same key is not poisoned: with metering working, the retry really starts the workflow.
    WorkflowStartResult retried = engine.start(tenantId, request);

    assertThat(retried.replayed()).isFalse();
    assertThat(retried.instance().state()).isEqualTo("RUNNING");
    assertThat(instanceRepository.findByTenantIdAndIdempotencyKey(tenantId, "quota-retry-key"))
        .hasValueSatisfying(
            instance -> {
              assertThat(instance.getState()).isEqualTo(WorkflowState.RUNNING);
              assertThat(instance.getId()).isEqualTo(retried.instance().id());
            });
  }

  private WorkflowDefinition publishedDefinition(UUID tenantId) {
    WorkflowDefinition definition = new WorkflowDefinition(tenantId, "Approval flow", null);
    definition.publish(1);
    WorkflowDefinition saved = definitionRepository.saveAndFlush(definition);
    WorkflowVersion version =
        versionRepository.saveAndFlush(
            new WorkflowVersion(tenantId, saved.getId(), 1, "{}", WorkflowStatus.PUBLISHED));
    nodeDefinitionRepository.saveAndFlush(
        new NodeDefinition(tenantId, version.getId(), "start", NodeType.START, "Start", "{}", 0));
    return saved;
  }
}
