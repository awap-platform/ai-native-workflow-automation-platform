"""Copilot action handler group: tasks (issue 434)."""

from __future__ import annotations

from typing import Any

from app.copilot.actions.spec import (
    AgentState,
)


class TaskActions:
    async def _query_tasks(self, state: AgentState) -> AgentState:
        call = await self.tools.invoke("query_tasks", {"mine": True}, state["security"])
        if not call.ok:
            return self._record(state, call, f"I could not query tasks: {call.error}")
        tasks = call.result if isinstance(call.result, list) else []
        if not tasks:
            return self._record(state, call, "You have no open tasks.", data=tasks)
        lines = [
            f"- {task.get('title', task.get('id', 'task'))} [{task.get('status', 'UNKNOWN')}]"
            for task in tasks[:10]
            if isinstance(task, dict)
        ]
        return self._record(
            state,
            call,
            "Your tasks:\n" + "\n".join(lines),
            data=tasks,
        )

    async def _complete_task(self, state: AgentState) -> AgentState:
        task_id = state.get("context", {}).get("taskId")
        decision = state.get("context", {}).get("decision", "complete")
        if not task_id:
            return self._invalid_action(
                state,
                "complete_task",
                "taskId is required",
                "Tell me which task to complete, or open it from the task list first.",
            )
        if decision not in {"approve", "reject", "complete"}:
            return self._invalid_action(
                state,
                "complete_task",
                f"unknown decision: {decision}",
                "That task decision is not supported. Use approve, reject or complete.",
            )
        if not state.get("confirm_high_risk"):
            state["requires_human_approval"] = True
            state["confidence"] = 0.8
            state["data"] = {"taskId": task_id, "decision": decision}
            state["answer"] = (
                "This task decision changes business state. Confirm and I will submit it with "
                "your comment."
            )
            return state
        call = await self.tools.invoke(
            "complete_task",
            {
                "taskId": task_id,
                "decision": decision,
                "comment": state.get("context", {}).get("comment"),
                "idempotencyKey": state.get("idempotency_key"),
            },
            state["security"],
            state.get("idempotency_key"),
        )
        answer = (
            f"Task decision submitted: {decision}."
            if call.ok
            else f"The task decision failed: {call.error}"
        )
        return self._record(
            state,
            call,
            answer,
            data=call.result,
            outcome=None if call.ok else "TOOL_FAILED",
        )

    async def _assign_task(self, state: AgentState) -> AgentState:
        """Resolve one tenant user, then assign only after explicit confirmation (issue #297)."""
        context = state.get("context", {})
        task_id = context.get("taskId")
        if not task_id:
            return self._invalid_action(
                state,
                "assign_task",
                "taskId is required",
                "Tell me which task to assign, or open it from the task list first.",
            )
        security = state["security"]
        assignee_id = context.get("assigneeId")
        resolved: dict[str, Any] | None = None
        if not assignee_id:
            query = (
                context.get("assigneeEmail")
                or context.get("assigneeName")
                or context.get("assignee")
            )
            if not query:
                state["requires_human_approval"] = True
                state["confidence"] = 0.4
                state["answer"] = (
                    "Who should the task be assigned to? Give an explicit user id, email or name "
                    "inside your tenant."
                )
                return state
            lookup = await self.tools.invoke(
                "find_user", {"query": str(query)}, security, state.get("idempotency_key")
            )
            state.setdefault("tool_calls", []).append(lookup.model_dump())
            if not lookup.ok:
                return self._record(
                    state,
                    lookup,
                    f"I could not resolve that assignee: {lookup.error}",
                )
            matches = lookup.result if isinstance(lookup.result, list) else []
            if len(matches) != 1 or not isinstance(matches[0], dict):
                state["requires_human_approval"] = True
                state["confidence"] = 0.3
                state["data"] = matches
                state["answer"] = (
                    "I found no unique user in your tenant for that assignee. I will not assign "
                    "the task without an explicit user id."
                    if not matches
                    else "More than one user matches that assignee. Give me the exact user id "
                    "so I do not assign the task to the wrong person."
                )
                return state
            resolved = matches[0]
            assignee_id = resolved.get("id")

        if not state.get("confirm_high_risk"):
            state["requires_human_approval"] = True
            state["confidence"] = 0.8
            state["data"] = {
                "taskId": task_id,
                "assigneeId": assignee_id,
                "assignee": resolved,
                "proposedAction": "assign_task",
            }
            state["answer"] = (
                "Assigning a task changes business state. Confirm that this is the right task and "
                "assignee; I will assign it only after your confirmation."
            )
            return state

        call = await self.tools.invoke(
            "assign_task",
            {
                "taskId": task_id,
                "assigneeId": assignee_id,
                "idempotencyKey": state.get("idempotency_key"),
            },
            security,
            state.get("idempotency_key"),
        )
        assignee_label = (
            resolved.get("fullName") or resolved.get("email")
            if isinstance(resolved, dict)
            else assignee_id
        )
        answer = (
            f"The task was assigned to {assignee_label}."
            if call.ok
            else f"The task could not be assigned: {call.error}"
        )
        return self._record(state, call, answer, data=call.result)
