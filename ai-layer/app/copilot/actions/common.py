"""Copilot action handler group: common (issue 434)."""

from __future__ import annotations

from typing import Any

from app.copilot.actions.registry import HIGH_RISK_ACTIONS
from app.copilot.actions.spec import (
    AgentState,
)
from app.copilot.guardrails import GuardrailViolation, estimate_confidence, sanitize_output
from app.copilot.models import BudgetUsage, CopilotAction, SecurityContext, ToolCall
from app.copilot.prompts import PROMPT_VERSION, prompt_hash
from app.copilot.proposals import (
    CONFIRM_FAILED,
    CONFIRMED,
    EXECUTING,
    PROPOSED,
    ApprovalProposal,
    payload_hash,
)


class CommonActionHelpers:
    async def _finalize(self, state: AgentState) -> AgentState:
        raw_answer = state.get("answer")
        if raw_answer is None or not str(raw_answer).strip():
            answer = (
                "I don't know. I could not produce an answer from the available tenant "
                "information, so I will not guess."
            )
            state["requires_human_approval"] = True
            state["outcome"] = state.get("outcome") or "NO_ANSWER"
            self._warn(
                state,
                "NO_ANSWER",
                "No grounded answer was produced; human review is required.",
                "warning",
            )
            self.metrics.increment("copilot.no_answer.empty")
        else:
            answer = str(raw_answer)
        action = state.get("action", CopilotAction.CHAT)
        high_risk = action in HIGH_RISK_ACTIONS
        output_report = self.semantic_guardrails.screen_output(answer, action.value, high_risk)
        # Preserve the input/tool block in the audit row instead of replacing it with the
        # (harmless) canned response's output assessment.
        if state.get("outcome") not in {"GUARDRAIL_BLOCKED", "GUARDRAIL_TOOL_BLOCKED"}:
            state["guardrail"] = output_report.audit_fields()
        if output_report.unavailable:
            self._warn(
                state,
                "GUARDRAIL_UNAVAILABLE",
                "The semantic guardrail classifier was unavailable for this response.",
                "warning",
            )
        if output_report.blocked:
            answer = (
                "The response was blocked by the semantic guardrails because it violated a "
                "configured policy."
            )
            state["requires_human_approval"] = True
            state["outcome"] = "GUARDRAIL_OUTPUT_BLOCKED"
            self._warn(
                state,
                "OUTPUT_BLOCKED",
                "The model response was blocked by the safety policy.",
                "error",
            )
            self.metrics.increment("copilot.guardrail.semantic_output_blocked")
        elif output_report.redacted and output_report.redacted_text is not None:
            answer = output_report.redacted_text
            self._warn(
                state,
                "OUTPUT_PII_REDACTED",
                "Personal data in the response was redacted.",
                "warning",
            )
            self.metrics.increment("copilot.guardrail.semantic_output_redacted")
        try:
            answer = sanitize_output(answer)
        except GuardrailViolation as ex:
            answer = f"The response was blocked by safety guardrails: {ex}"
            state["requires_human_approval"] = True
            state["outcome"] = "GUARDRAIL_OUTPUT_BLOCKED"
            self._warn(state, "OUTPUT_BLOCKED", str(ex), "error")
            self.metrics.increment("copilot.guardrail.output_blocked")
        state["answer"] = answer
        state["confidence"] = state.get("confidence", estimate_confidence(answer, action.value))
        if state["confidence"] < self.confidence_threshold:
            state["requires_human_approval"] = True
            self._warn(
                state,
                "LOW_CONFIDENCE",
                f"Confidence {state['confidence']:.2f} is below the "
                f"{self.confidence_threshold:.2f} threshold; human review is required.",
                "warning",
            )
            self.metrics.increment("copilot.hitl.low_confidence")

        security = state["security"]
        outcome = state.get("outcome") or (
            "HITL" if state.get("requires_human_approval") else "SUCCESS"
        )
        state["outcome"] = outcome
        proposal = state.get("proposal") or {}
        route = state.get("route", {})
        retrieved = state.get("retrieved") or {}
        audit_payload = {
            "action": action.value,
            "intentMatches": list(state.get("intent_matches", [])),
            "confidence": round(state["confidence"], 4),
            "requiresHumanApproval": state.get("requires_human_approval", False),
            "model": route.get("model"),
            "modelTier": route.get("tier"),
            "routingPolicy": route.get("routingPolicy"),
            "routingReason": route.get("routingReason"),
            "estimatedCostMicros": route.get("estimatedCostMicros"),
            "remainingBudgetTokens": route.get("remainingBudgetTokens"),
            "latencyBudgetMs": route.get("latencyBudgetMs"),
            "promptKey": state.get("prompt_key", "chat"),
            "promptVersion": PROMPT_VERSION,
            "promptHash": state.get("prompt_hash", prompt_hash("chat")),
            "tools": [call["name"] for call in state.get("tool_calls", [])],
            "provider": state.get("provider"),
            "fallbackReason": state.get("fallback_reason"),
            "llmTokens": _llm_tokens(state),
            "llmCostMicros": _llm_cost(state),
            "cacheHit": _llm_cached(state),
            "outcome": outcome,
            **state.get("guardrail", {}),
            "proposalId": proposal.get("proposalId"),
            "proposalHash": proposal.get("proposalHash"),
            "proposalAction": proposal.get("proposalAction"),
            "proposalExpiresAt": proposal.get("expiresAt"),
            "decision": proposal.get("decision"),
            "retrievedDocumentIds": retrieved.get("documentIds"),
            "retrievedChunkRefs": retrieved.get("chunkRefs"),
            "knowledgePromptKey": retrieved.get("promptKey"),
            "knowledgePromptVersion": retrieved.get("promptVersion"),
            "summaryTruncated": retrieved.get("truncated"),
        }
        audit = await self.tools.invoke("audit_decision", audit_payload, security)
        state.setdefault("tool_calls", []).append(audit.model_dump())
        self.metrics.increment("copilot.requests")
        return state

    # ------------------------------------------------------------------ intent handlers

    def _invalid_action(
        self, state: AgentState, tool_name: str, error: str, message: str
    ) -> AgentState:
        """Surface a validation failure without invoking a state-changing tool."""
        state["requires_human_approval"] = True
        state["confidence"] = 0.0
        state["data"] = {"errorCode": "VALIDATION_FAILED", "detail": error}
        state["answer"] = message
        state.setdefault("tool_calls", []).append(
            ToolCall(name=tool_name, ok=False, error=error).model_dump()
        )
        self.metrics.increment(f"copilot.tool.validation_failed.{tool_name}")
        return state

    def _reject_proposal(self, state: AgentState, code: str, message: str) -> AgentState:
        """Fail closed without calling any state-changing tool."""
        state["requires_human_approval"] = True
        state["confidence"] = 0.0
        state["outcome"] = code
        state["data"] = {"errorCode": code}
        state["answer"] = message
        self.metrics.increment(f"copilot.hitl.rejected.{code.lower()}")
        return state

    # --------------------------------------------------------- high-risk authorisation

    @staticmethod
    def _execution_key(state: AgentState, proposal: ApprovalProposal) -> str:
        """The caller's idempotency key when it supplied one, otherwise the proposal id.

        Both are single-use server-side values: the backend dedupes on the client key, and the
        proposal id makes a confirmation replay safe even when the client key is absent.
        """
        return state.get("idempotency_key") or proposal.proposal_id

    @staticmethod
    def _proposal_reference(state: AgentState) -> tuple[str | None, str | None]:
        """Read the proposal the caller presents, from the top-level fields or the context.

        The top-level ``proposal_id``/``proposal_hash`` fields are canonical; the context spelling
        stays readable so an older client keeps working. Neither is trusted: both are only ever
        compared against the server-side proposal and the payload that is about to be executed.
        """
        context = state.get("context") or {}
        proposal_id = state.get("proposal_id") or context.get("proposalId")
        proposal_hash_supplied = state.get("proposal_hash") or context.get("proposalHash")
        return (
            str(proposal_id) if proposal_id else None,
            str(proposal_hash_supplied) if proposal_hash_supplied else None,
        )

    def _authorize_high_risk(
        self,
        state: AgentState,
        *,
        proposed_action: str,
        tool_payload: dict[str, Any],
        preview: dict[str, Any],
        preview_answer: str,
        confidence: float = 0.8,
    ) -> ApprovalProposal | None:
        """Return a proposal that authorises execution, or ``None`` meaning "do not execute".

        ``None`` always leaves the response self-contained: either a fresh preview was issued
        (``state['data']`` carries ``proposalId``/``proposalHash``/``expiresAt``) or the
        confirmation was rejected with a machine-readable ``errorCode``. A boolean in the request
        body is never enough: execution needs an explicit confirmation *and* the server-issued
        proposal whose hash still matches the payload about to be sent to the tool.
        """
        security = state["security"]
        bound_payload = {"action": proposed_action, **tool_payload}
        if not state.get("confirm_high_risk"):
            return self._propose(state, bound_payload, preview, preview_answer, confidence)

        proposal_id, supplied_hash = self._proposal_reference(state)
        if not proposal_id or not supplied_hash:
            self._reject_proposal(
                state,
                "PROPOSAL_REQUIRED",
                "Confirmation requires the proposal id and payload hash issued by the preview "
                "step. Nothing was executed; ask for the preview again.",
            )
            return None
        proposal = self.approval_proposals.get(proposal_id, security.tenant_id, security.user_id)
        if proposal is None:
            self._reject_proposal(
                state,
                "PROPOSAL_UNKNOWN_OR_EXPIRED",
                "That proposal is unknown, belongs to another caller, or has expired. Nothing "
                "was executed; ask for the preview again.",
            )
            return None
        if proposal.action != proposed_action or proposal.payload.get("action") != proposed_action:
            self._reject_proposal(
                state,
                "PROPOSAL_ACTION_MISMATCH",
                "That proposal was issued for a different action. Nothing was executed; ask for "
                "the preview again.",
            )
            return None
        expected_hash = payload_hash(bound_payload)
        if supplied_hash != proposal.proposal_hash or expected_hash != proposal.proposal_hash:
            self._reject_proposal(
                state,
                "PROPOSAL_PAYLOAD_MISMATCH",
                "The confirmation does not match the proposed payload. Nothing was executed; ask "
                "for the preview again.",
            )
            return None
        if proposal.status == CONFIRMED:
            state["proposal"] = proposal.audit_record(CONFIRMED)
            state["outcome"] = CONFIRMED
            state["data"] = proposal.result
            state["confidence"] = 0.95
            state["answer"] = (
                "This proposal was already confirmed; the existing result is reused and no "
                "second action was executed."
            )
            self.metrics.increment("copilot.hitl.confirmed_duplicate")
            return None
        if not self.approval_proposals.claim(proposal):
            state["proposal"] = proposal.audit_record(EXECUTING)
            self._reject_proposal(
                state,
                "PROPOSAL_IN_PROGRESS",
                "Another confirmation for this proposal is still running. Nothing else was "
                "executed; reload the result instead of confirming twice.",
            )
            return None
        return proposal

    def _propose(
        self,
        state: AgentState,
        bound_payload: dict[str, Any],
        preview: dict[str, Any],
        answer: str,
        confidence: float,
    ) -> None:
        """Issue a preview proposal; no state-changing tool is invoked."""
        proposal = self.approval_proposals.propose(
            state["security"], bound_payload, state.get("idempotency_key")
        )
        state["proposal"] = proposal.audit_record(PROPOSED)
        state["outcome"] = PROPOSED
        state["requires_human_approval"] = True
        state["confidence"] = confidence
        state["data"] = {
            **preview,
            "proposedAction": bound_payload["action"],
            "proposalId": proposal.proposal_id,
            "proposalHash": proposal.proposal_hash,
            "expiresAt": proposal.expires_at,
        }
        state["answer"] = answer
        self.metrics.increment("copilot.hitl.proposed")
        return None

    def _settle_proposal(
        self,
        state: AgentState,
        proposal: ApprovalProposal,
        call: ToolCall,
        success_answer: str,
        failure_answer: str,
    ) -> AgentState:
        """Record the single execution of a claimed proposal and release it on failure."""
        if call.ok:
            self.approval_proposals.mark_confirmed(proposal, call.result)
            state["proposal"] = proposal.audit_record(CONFIRMED)
            state["outcome"] = CONFIRMED
            state["confidence"] = 0.95
            answer = success_answer
        else:
            self.approval_proposals.release(proposal)
            state["proposal"] = proposal.audit_record(CONFIRM_FAILED)
            state["outcome"] = CONFIRM_FAILED
            state["requires_human_approval"] = True
            answer = failure_answer
        self.metrics.increment("copilot.hitl.confirmed")
        return self._record(state, call, answer, data=call.result)

    def _warn(
        self,
        state: AgentState,
        code: str,
        message: str,
        severity: str = "warning",
    ) -> None:
        """Attach one deduplicated user-facing warning to the response."""
        warnings = state.setdefault("warnings", [])
        if any(existing.get("code") == code for existing in warnings):
            return
        warnings.append({"code": code, "message": message, "severity": severity})

    def _budget_usage(
        self,
        security: SecurityContext,
        route: dict[str, Any],
        usage: Any,
    ) -> BudgetUsage:
        """Report remaining budget without inventing a value when none is configured."""
        snapshot = self.llm_gateway.budget_snapshot(security.tenant_id)
        remaining = security.remaining_budget_tokens
        if remaining is None:
            remaining = snapshot.get("remaining_tokens")
        used = None
        if usage is not None:
            used = int(usage.prompt_tokens) + int(usage.completion_tokens)
        return BudgetUsage(
            remaining_tokens=remaining,
            monthly_budget_tokens=snapshot.get("monthly_budget_tokens"),
            used_tokens=used if used is not None else snapshot.get("used_tokens"),
            estimated_cost_micros=route.get("estimatedCostMicros"),
        )

    def _record(
        self,
        state: AgentState,
        call: ToolCall,
        answer: str,
        data: Any = None,
        confidence: float | None = None,
        outcome: str | None = None,
        requires_human_approval: bool | None = None,
    ) -> AgentState:
        state.setdefault("tool_calls", []).append(call.model_dump())
        state["answer"] = answer
        state["data"] = data if data is not None else call.result
        state["confidence"] = (
            confidence
            if confidence is not None
            else estimate_confidence(answer, state.get("action", CopilotAction.CHAT).value)
        )
        if outcome is not None:
            state["outcome"] = outcome
        if requires_human_approval is not None:
            state["requires_human_approval"] = requires_human_approval
        return state

    def _workflow_answer(self, call: ToolCall) -> str:
        if not call.ok:
            return f"Workflow discovery failed: {call.error}"
        result = call.result
        if isinstance(result, list):
            if not result:
                return "No published workflow matches this request."
            titles = [
                item.get("name") or item.get("id") for item in result[:5] if isinstance(item, dict)
            ]
            return "Matching workflows: " + ", ".join(str(title) for title in titles)
        if isinstance(result, dict):
            return f"Matching workflow: {result.get('name') or result.get('id')}"
        return "No published workflow matches this request."

    @staticmethod
    def _first_workflow_id(result: Any) -> str | None:
        if isinstance(result, list):
            for item in result:
                if isinstance(item, dict) and item.get("id"):
                    return str(item["id"])
        if isinstance(result, dict) and result.get("id"):
            return str(result["id"])
        return None


def _llm_tokens(state: AgentState) -> int:
    usage = state.get("llm_usage")
    return 0 if usage is None else usage.prompt_tokens + usage.completion_tokens


def _llm_cost(state: AgentState) -> int:
    usage = state.get("llm_usage")
    return 0 if usage is None else usage.cost_micros


def _llm_cached(state: AgentState) -> bool:
    usage = state.get("llm_usage")
    return bool(usage is not None and usage.cached)
