"""Copilot action handler group: workflows (issue 434)."""

from __future__ import annotations

from app.copilot.actions.spec import (
    AgentState,
)
from app.copilot.models import ToolCall


class WorkflowActions:
    async def _discover_workflow(self, state: AgentState) -> AgentState:
        security = state["security"]
        call = await self.tools.invoke("find_workflow", {"query": state["message"]}, security)
        return self._record(state, call, self._workflow_answer(call))

    async def _start_workflow(self, state: AgentState) -> AgentState:
        security = state["security"]
        direct_id = state.get("context", {}).get("workflowId")
        if direct_id:
            workflow_id = str(direct_id)
            discovery = ToolCall(name="find_workflow", ok=True, result={"id": workflow_id})
        else:
            discovery = await self.tools.invoke(
                "find_workflow", {"query": state["message"]}, security
            )
            state.setdefault("tool_calls", []).append(discovery.model_dump())
            if not discovery.ok or not discovery.result:
                return self._record(
                    state, discovery, "I could not find a workflow that matches this request."
                )
            workflow_id = self._first_workflow_id(discovery.result)
            if not workflow_id:
                return self._record(state, discovery, "No published workflow matches this request.")
        if not state.get("confirm_high_risk"):
            state["data"] = {"workflowId": workflow_id, "proposedAction": "start_workflow"}
            state["requires_human_approval"] = True
            state["confidence"] = 0.82
            state["answer"] = (
                "I found a matching workflow. Confirm that you want me to start it; I will not "
                "start a process without explicit confirmation."
            )
            return state
        call = await self.tools.invoke(
            "create_workflow_instance",
            {
                "workflowId": workflow_id,
                "context": state.get("context", {}),
                "idempotencyKey": state.get("idempotency_key"),
            },
            security,
            state.get("idempotency_key"),
        )
        state["idempotency_key"] = state.get("idempotency_key")
        answer = (
            "The workflow was started. "
            if call.ok
            else f"The workflow could not be started: {call.error}"
        )
        return self._record(state, call, answer, data=call.result)
