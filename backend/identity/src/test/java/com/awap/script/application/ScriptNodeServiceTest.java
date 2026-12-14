package com.awap.script.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.awap.ai.domain.AutomationAudit;
import com.awap.ai.infrastructure.AutomationAuditRepository;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ScriptNodeServiceTest {

  private final AutomationAuditRepository auditRepository = mock(AutomationAuditRepository.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final UUID tenantId = UUID.randomUUID();
  private final UUID instanceId = UUID.randomUUID();

  private ScriptNodeService service(boolean enabled, ScriptSandbox sandbox) {
    return new ScriptNodeService(sandbox, auditRepository, new ObjectMapper(), enabled, 256);
  }

  private ScriptSandbox sandbox() {
    return new ScriptSandbox(
        1_000, 256, Executors.newVirtualThreadPerTaskExecutor(), 0, 4, registry);
  }

  private double evaluationCount(String outcome) {
    var counter = registry.find("awap.script.evaluations").tag("outcome", outcome).counter();
    assertThat(counter).isNotNull();
    return counter.count();
  }

  private double totalEvaluations() {
    return registry.get("awap.script.evaluations").counters().stream()
        .mapToDouble(counter -> counter.count())
        .sum();
  }

  private void assertNoDuplicateExecutionMetric() {
    assertThat(registry.find("awap.script.executions").counters()).isEmpty();
    assertThat(registry.find("awap.script.executions").counter()).isNull();
  }

  @Test
  void disabledNodeFailsClosed() {
    ScriptNodeService service = service(false, sandbox());

    assertThatThrownBy(() -> service.execute(tenantId, instanceId, "s1", "1 + 1", "{}"))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(501));
    assertThat(lastAudit().getOutcome()).isEqualTo("FAILED");
    assertThat(registry.find("awap.script.evaluations").counters()).isEmpty();
    assertNoDuplicateExecutionMetric();
  }

  @Test
  void computesAValueAndAuditsTheExecution() {
    ScriptNodeService service = service(true, sandbox());

    ScriptNodeService.ScriptResult result =
        service.execute(tenantId, instanceId, "s1", "ctx.total * 2", "{\"total\": 21}");

    assertThat(result.output()).isEqualTo("42");
    assertThat(result.type()).isEqualTo("number");
    AutomationAudit audit = lastAudit();
    assertThat(audit.getKind()).isEqualTo(AutomationAudit.AuditKind.SCRIPT);
    assertThat(audit.getOutcome()).isEqualTo("SUCCESS");
    assertThat(audit.getPromptHash()).hasSize(64);
    assertThat(evaluationCount("success")).isEqualTo(1.0);
    assertThat(totalEvaluations()).isEqualTo(1.0);
    assertNoDuplicateExecutionMetric();
  }

  @Test
  void timeoutReturns408AndIsAudited() {
    ScriptSandbox slow =
        new ScriptSandbox(5, 256, Executors.newVirtualThreadPerTaskExecutor(), 200, 4, registry);
    ScriptNodeService service = service(true, slow);

    assertThatThrownBy(() -> service.execute(tenantId, instanceId, "s1", "1 + 1", "{}"))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(408));
    assertThat(lastAudit().getOutcome()).isEqualTo("TIMEOUT");
    assertThat(evaluationCount("timeout")).isEqualTo(1.0);
    assertThat(totalEvaluations()).isEqualTo(1.0);
    assertNoDuplicateExecutionMetric();
  }

  @Test
  void rejectsNonObjectContextAndOversizedPayloads() {
    ScriptNodeService service = service(true, sandbox());

    assertThatThrownBy(() -> service.execute(tenantId, instanceId, "s1", "1 + 1", "[1,2]"))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(400));
    assertThatThrownBy(
            () ->
                service.execute(
                    tenantId, instanceId, "s1", "1 + 1", "{\"blob\":\"" + "a".repeat(300) + "\"}"))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(400));
    // Rejected before the sandbox: no evaluation happened and no metric was fabricated.
    assertThat(registry.find("awap.script.evaluations").counters()).isEmpty();
    assertNoDuplicateExecutionMetric();
  }

  @Test
  void blockingScriptIsAuditedAsFailure() {
    ScriptNodeService service = service(true, sandbox());

    assertThatThrownBy(
            () -> service.execute(tenantId, instanceId, "s1", "Runtime.getRuntime()", "{}"))
        .isInstanceOf(AwapException.class)
        .satisfies(ex -> assertThat(((AwapException) ex).status().value()).isEqualTo(400));
    assertThat(lastAudit().getOutcome()).isEqualTo("FAILED");
    assertThat(evaluationCount("failed")).isEqualTo(1.0);
    assertThat(totalEvaluations()).isEqualTo(1.0);
    assertNoDuplicateExecutionMetric();
  }

  @Test
  void sandboxSaturationReturns503WithTheDocumentedCode() throws Exception {
    ScriptSandbox limited =
        new ScriptSandbox(
            2_000, 256, Executors.newVirtualThreadPerTaskExecutor(), 300, 1, registry);
    ScriptNodeService service = service(true, limited);

    ExecutorService pool = Executors.newSingleThreadExecutor();
    Future<?> first = pool.submit(() -> limited.evaluate("1 + 1", java.util.Map.of()));
    Thread.sleep(50);
    try {
      assertThatThrownBy(() -> service.execute(tenantId, instanceId, "s1", "1 + 1", "{}"))
          .isInstanceOf(AwapException.class)
          .satisfies(
              ex -> {
                AwapException awap = (AwapException) ex;
                assertThat(awap.status().value()).isEqualTo(503);
                assertThat(awap.errorCode()).isEqualTo(ErrorCode.SCRIPT_SANDBOX_SATURATED);
              });
      assertThat(lastAudit().getOutcome()).isEqualTo("REJECTED");
      assertThat(evaluationCount("rejected")).isEqualTo(1.0);
      assertNoDuplicateExecutionMetric();
    } finally {
      first.get(5, TimeUnit.SECONDS);
      pool.shutdownNow();
    }
    // The first call records its success only after the worker completes.
    assertThat(evaluationCount("success")).isEqualTo(1.0);
    assertThat(totalEvaluations()).isEqualTo(2.0);
    assertNoDuplicateExecutionMetric();
  }

  private AutomationAudit lastAudit() {
    ArgumentCaptor<AutomationAudit> captor = ArgumentCaptor.forClass(AutomationAudit.class);
    verify(auditRepository, org.mockito.Mockito.atLeastOnce()).save(captor.capture());
    return captor.getAllValues().get(captor.getAllValues().size() - 1);
  }
}
