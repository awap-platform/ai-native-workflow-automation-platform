package com.awap.task.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Unit tests for the single task object-authorization policy (issue #400, ADR-0011). */
class TaskAccessPolicyTest {

  private final TaskAccessPolicy policy = TaskAccessPolicy.INSTANCE;
  private final UUID tenantId = UUID.randomUUID();
  private final UUID assignee = UUID.randomUUID();
  private final UUID creator = UUID.randomUUID();

  private Task assignedTask() {
    return new Task(tenantId, null, null, "Review", null, assignee);
  }

  private Task taskCreatedBy(UUID createdBy) {
    Task task = assignedTask();
    setCreatedBy(task, createdBy);
    return task;
  }

  private static void setCreatedBy(Task task, UUID createdBy) {
    try {
      Field field = Task.class.getDeclaredField("createdBy");
      field.setAccessible(true);
      field.set(task, createdBy);
    } catch (ReflectiveOperationException ex) {
      throw new IllegalStateException("Unable to set createdBy for the policy test.", ex);
    }
  }

  @Test
  void assigneeAndTenantWideRolesMayComplete() {
    Task task = assignedTask();

    assertThatCode(() -> policy.assertCanComplete(task, assignee, "EMPLOYEE"))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.assertCanComplete(task, UUID.randomUUID(), "MANAGER"))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.assertCanComplete(task, UUID.randomUUID(), "TENANT_ADMIN"))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.assertCanComplete(task, UUID.randomUUID(), "SYSTEM_ADMIN"))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.assertCanComplete(task, null, "SYSTEM")).doesNotThrowAnyException();
  }

  @Test
  void anotherEmployeeCannotComplete() {
    assertThatThrownBy(
            () -> policy.assertCanComplete(assignedTask(), UUID.randomUUID(), "EMPLOYEE"))
        .isInstanceOf(TaskAccessDeniedException.class)
        .hasMessageContaining("another user");
  }

  @Test
  void anUnassignedTaskMustBeClaimedBeforeCompletion() {
    Task open = new Task(tenantId, null, null, "Open", null, null);

    assertThatThrownBy(() -> policy.assertCanComplete(open, UUID.randomUUID(), "OPERATIONS"))
        .isInstanceOf(TaskAccessDeniedException.class)
        .hasMessageContaining("must be claimed");
  }

  @Test
  void aMissingActorOrRoleIsDeniedForUserRoles() {
    Task task = assignedTask();

    assertThatThrownBy(() -> policy.assertCanComplete(task, null, "EMPLOYEE"))
        .isInstanceOf(TaskAccessDeniedException.class)
        .hasMessageContaining("authenticated actor");
    assertThatThrownBy(() -> policy.assertCanComplete(task, assignee, null))
        .isInstanceOf(TaskAccessDeniedException.class)
        .hasMessageContaining("actor role");
    assertThatThrownBy(() -> policy.assertCanComplete(task, assignee, " "))
        .isInstanceOf(TaskAccessDeniedException.class)
        .hasMessageContaining("actor role");
  }

  @Test
  void roleMatchingIsExactSoLowercaseManagerIsNotPrivileged() {
    assertThatThrownBy(() -> policy.assertCanComplete(assignedTask(), UUID.randomUUID(), "manager"))
        .isInstanceOf(TaskAccessDeniedException.class);
  }

  @Test
  void creatorsAndAssigneesMayAssignOrEscalateAClaimedTask() {
    Task task = taskCreatedBy(creator);

    assertThatCode(() -> policy.assertCanAssign(task, assignee, "EMPLOYEE"))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.assertCanAssign(task, creator, "EMPLOYEE"))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.assertCanEscalate(task, assignee, "EMPLOYEE"))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.assertCanEscalate(task, creator, "EMPLOYEE"))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.assertCanAssign(task, UUID.randomUUID(), "MANAGER"))
        .doesNotThrowAnyException();
  }

  @Test
  void assignmentByAnUnauthenticatedActorIsDeniedWithAStableMessage() {
    Task task = taskCreatedBy(creator);

    assertThatThrownBy(() -> policy.assertCanAssign(task, null, "EMPLOYEE"))
        .isInstanceOf(TaskAccessDeniedException.class)
        .hasMessageContaining("authenticated actor");
    assertThatThrownBy(() -> policy.assertCanAssign(task, creator, null))
        .isInstanceOf(TaskAccessDeniedException.class)
        .hasMessageContaining("actor role");
  }

  @Test
  void strangersCannotAssignOrEscalate() {
    Task task = taskCreatedBy(creator);

    assertThatThrownBy(() -> policy.assertCanAssign(task, UUID.randomUUID(), "EMPLOYEE"))
        .isInstanceOf(TaskAccessDeniedException.class);
    assertThatThrownBy(() -> policy.assertCanEscalate(task, UUID.randomUUID(), "OPERATIONS"))
        .isInstanceOf(TaskAccessDeniedException.class);
  }

  @Test
  void anUnassignedTaskCannotBeAssignedOrEscalatedByAnEmployee() {
    Task open = new Task(tenantId, null, null, "Open", null, null);
    setCreatedBy(open, creator);

    assertThatThrownBy(() -> policy.assertCanAssign(open, creator, "EMPLOYEE"))
        .isInstanceOf(TaskAccessDeniedException.class)
        .hasMessageContaining("must be claimed");
    assertThatThrownBy(() -> policy.assertCanEscalate(open, creator, "EMPLOYEE"))
        .isInstanceOf(TaskAccessDeniedException.class)
        .hasMessageContaining("must be claimed");
  }

  @Test
  void assigneesCreatorsAndManagersMayView() {
    Task task = taskCreatedBy(creator);

    assertThatCode(() -> policy.assertCanView(task, assignee, "EMPLOYEE"))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.assertCanView(task, creator, "EMPLOYEE"))
        .doesNotThrowAnyException();
    assertThatCode(() -> policy.assertCanView(task, UUID.randomUUID(), "MANAGER"))
        .doesNotThrowAnyException();
  }

  @Test
  void strangersAndLegacyRowsWithoutACreatorAreNotViewable() {
    Task legacy = new Task(tenantId, null, null, "Legacy", null, assignee);

    assertThatThrownBy(() -> policy.assertCanView(legacy, UUID.randomUUID(), "EMPLOYEE"))
        .isInstanceOf(TaskAccessDeniedException.class)
        .hasMessageContaining("not visible");
    assertThatThrownBy(() -> policy.assertCanView(legacy, null, "EMPLOYEE"))
        .isInstanceOf(TaskAccessDeniedException.class);
  }

  @Test
  void classifiesTenantWideAndSystemRoles() {
    assertThat(policy.isTenantWide("SYSTEM_ADMIN")).isTrue();
    assertThat(policy.isTenantWide("TENANT_ADMIN")).isTrue();
    assertThat(policy.isTenantWide("MANAGER")).isTrue();
    assertThat(policy.isTenantWide("EMPLOYEE")).isFalse();
    assertThat(policy.isTenantWide(null)).isFalse();
    assertThat(policy.isSystem("SYSTEM")).isTrue();
    assertThat(policy.isSystem("EMPLOYEE")).isFalse();
    assertThat(policy.isSystem(null)).isFalse();
  }
}
