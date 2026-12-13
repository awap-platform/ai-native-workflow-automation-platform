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
        """Discover a workflow, then start it only after a bound, explicit confirmation."""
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
        context = state.get("context", {})
        # The proposal binds every parameter that will be sent to the tool (issue 536).
        proposal = self._authorize_high_risk(
            state,
            proposed_action="start_workflow",
            tool_payload={"workflowId": workflow_id, "context": context},
            preview={"workflowId": workflow_id},
            preview_answer=(
                "I found a matching workflow. Confirm that you want me to start it; I will not "
                "start a process without explicit confirmation."
            ),
            confidence=0.82,
        )
        if proposal is None:
            return state
        call = await self.tools.invoke(
            "create_workflow_instance",
            {
                "workflowId": workflow_id,
                "context": context,
                # The confirmed execution keeps the caller's idempotency key (or the proposal id):
                # a replayed confirmation can never start a second instance.
                "idempotencyKey": self._execution_key(state, proposal),
            },
            security,
            self._execution_key(state, proposal),
        )
        return self._settle_proposal(
            state,
            proposal,
            call,
            success_answer="The workflow was started.",
            failure_answer=f"The workflow could not be started: {call.error}",
        )
