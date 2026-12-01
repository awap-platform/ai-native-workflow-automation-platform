import { ApiError, authFetch, authPost, authDelete } from "./client";
import type {
  TaskDto,
  TaskCommentDto,
  TaskAttachmentDto,
  TaskActivityDto,
  TaskActionInput,
} from "./types";
export function listTasks(): Promise<TaskDto[]> {
  return authFetch<TaskDto[]>("/api/v1/tasks");
}

/** Tasks assigned to the signed-in user; the inbox "mine" view reads this contract directly. */
export function listMyTasks(): Promise<TaskDto[]> {
  return authFetch<TaskDto[]>("/api/v1/tasks/mine");
}

export function fetchTaskComments(id: string): Promise<TaskCommentDto[]> {
  return authFetch<TaskCommentDto[]>(`/api/v1/tasks/${encodeURIComponent(id)}/comments`);
}

export function createTaskComment(id: string, body: string): Promise<TaskCommentDto> {
  return authPost<TaskCommentDto>(`/api/v1/tasks/${encodeURIComponent(id)}/comments`, { body });
}

/** Soft-deletes a comment; the backend only accepts this for the comment's author. */
export function deleteTaskComment(id: string, commentId: string): Promise<void> {
  return authDelete<void>(
    `/api/v1/tasks/${encodeURIComponent(id)}/comments/${encodeURIComponent(commentId)}`,
  );
}

export function fetchTaskAttachments(id: string): Promise<TaskAttachmentDto[]> {
  return authFetch<TaskAttachmentDto[]>(`/api/v1/tasks/${encodeURIComponent(id)}/attachments`);
}

export function attachTaskFile(id: string, fileId: string): Promise<TaskAttachmentDto> {
  return authPost<TaskAttachmentDto>(`/api/v1/tasks/${encodeURIComponent(id)}/attachments`, {
    fileId,
  });
}

export function fetchTaskActivity(id: string): Promise<TaskActivityDto[]> {
  return authFetch<TaskActivityDto[]>(`/api/v1/tasks/${encodeURIComponent(id)}/activity`);
}

export function approveTask(id: string, comment?: string): Promise<TaskDto> {
  return authPost<TaskDto>(`/api/v1/tasks/${id}/approve`, { comment });
}

export function rejectTask(id: string, comment?: string): Promise<TaskDto> {
  return authPost<TaskDto>(`/api/v1/tasks/${id}/reject`, { comment });
}

/** Assigns (or reassigns) a task; the response carries the authoritative status and version. */
export function assignTask(id: string, assigneeId: string): Promise<TaskDto> {
  return authPost<TaskDto>(`/api/v1/tasks/${id}/assign`, { assigneeId });
}

/** Claims an unassigned task for the signed-in user. */
export function claimTask(id: string): Promise<TaskDto> {
  return authPost<TaskDto>(`/api/v1/tasks/${id}/claim`, undefined);
}

/** Completes an assigned or in-progress task. */
export function completeTask(id: string): Promise<TaskDto> {
  return authPost<TaskDto>(`/api/v1/tasks/${id}/complete`, undefined);
}

/** Escalates to another assignee and restarts the one-hour SLA window on the server. */
export function escalateTask(id: string, assigneeId: string): Promise<TaskDto> {
  return authPost<TaskDto>(`/api/v1/tasks/${id}/escalate`, { assigneeId });
}

/** Single seam for every work item action so bulk execution reuses the same behaviour. */
export function runTaskAction({
  id,
  action,
  comment,
  assigneeId,
}: TaskActionInput): Promise<TaskDto> {
  switch (action) {
    case "approve":
      return approveTask(id, comment);
    case "reject":
      return rejectTask(id, comment);
    case "complete":
      return completeTask(id);
    case "claim":
      return claimTask(id);
    case "assign":
    case "escalate":
      if (!assigneeId) {
        return Promise.reject(new ApiError(400, "Choose an assignee first."));
      }
      return action === "assign" ? assignTask(id, assigneeId) : escalateTask(id, assigneeId);
  }
}
