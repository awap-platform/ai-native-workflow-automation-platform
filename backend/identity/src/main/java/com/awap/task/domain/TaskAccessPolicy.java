package com.awap.task.domain;

import java.util.Set;
import java.util.UUID;

/**
 * Single source of truth for object-level authorization on tasks (issue #400).
 *
 * <p>Tenant-wide roles may act on every task of their tenant. Every other role may only act on a
 * task they are assigned to or, for assignment/escalation and reads, that they created. An
 * unassigned task must be claimed before it can be completed, assigned or escalated.
 *
 * <p>The class is intentionally framework-free: it is in the domain layer and therefore must not
 * depend on Spring or HTTP types. {@link TaskService} maps {@link TaskAccessDeniedException} to the
 * public {@code TASK_ACCESS_DENIED} error.
 */
public final class TaskAccessPolicy {

  /** Shared, stateless instance so callers do not have to construct a policy per request. */
  public static final TaskAccessPolicy INSTANCE = new TaskAccessPolicy();

  private static final Set<String> TENANT_WIDE = Set.of("SYSTEM_ADMIN", "TENANT_ADMIN", "MANAGER");
  private static final Set<String> SYSTEM = Set.of("SYSTEM");

  /** Returns true when the role may act on every task of its tenant. */
  public boolean isTenantWide(String role) {
    return role != null && TENANT_WIDE.contains(role);
  }

  /** Returns true when the role represents a system actor that has no human identity. */
  public boolean isSystem(String role) {
    return role != null && SYSTEM.contains(role);
  }

  public void assertCanComplete(Task task, UUID actorId, String actorRole) {
    if (privileged(actorRole)) {
      return;
    }
    requireActor(actorId, actorRole);
    if (task.getAssigneeId() == null) {
      throw denied("An unassigned task must be claimed before it can be completed.");
    }
    if (!task.getAssigneeId().equals(actorId)) {
      throw denied("Task is assigned to another user.");
    }
  }

  public void assertCanAssign(Task task, UUID actorId, String actorRole) {
    assertCanMutateAssignment(task, actorId, actorRole);
  }

  public void assertCanEscalate(Task task, UUID actorId, String actorRole) {
    assertCanMutateAssignment(task, actorId, actorRole);
  }

  public void assertCanView(Task task, UUID actorId, String actorRole) {
    if (privileged(actorRole)) {
      return;
    }
    requireActor(actorId, actorRole);
    boolean assignee = actorId.equals(task.getAssigneeId());
    boolean creator = task.getCreatedBy() != null && actorId.equals(task.getCreatedBy());
    if (!assignee && !creator) {
      throw denied("Task is not visible to this user.");
    }
  }

  private void assertCanMutateAssignment(Task task, UUID actorId, String actorRole) {
    if (privileged(actorRole)) {
      return;
    }
    requireActor(actorId, actorRole);
    if (task.getAssigneeId() == null) {
      throw denied("An unassigned task must be claimed before it can be assigned or escalated.");
    }
    boolean assignee = task.getAssigneeId().equals(actorId);
    boolean creator = task.getCreatedBy() != null && actorId.equals(task.getCreatedBy());
    if (!assignee && !creator) {
      throw denied("Task is assigned to another user.");
    }
  }

  private boolean privileged(String role) {
    return isTenantWide(role) || isSystem(role);
  }

  private void requireActor(UUID actorId, String actorRole) {
    if (actorRole == null || actorRole.isBlank()) {
      throw denied("An authenticated actor role is required.");
    }
    if (actorId == null) {
      throw denied("An authenticated actor is required.");
    }
  }

  private static TaskAccessDeniedException denied(String message) {
    return new TaskAccessDeniedException(message);
  }
}
