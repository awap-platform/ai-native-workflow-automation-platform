"""Copilot action handler group: notifications (issue 434)."""

from __future__ import annotations

from app.copilot.actions.spec import (
    NOTIFICATION_CHANNELS,
    NOTIFICATION_LOCALES,
    NOTIFICATION_TEMPLATES,
    AgentState,
)
from app.copilot.models import ToolCall
from app.copilot.proposals import CONFIRMED, PROPOSED, payload_hash


class NotificationActions:
    async def _send_notification(self, state: AgentState) -> AgentState:
        """Validate, dedupe and confirm a notification before sending it (issue #297)."""
        context = state.get("context", {})
        recipient = (
            context.get("recipient") or context.get("recipientEmail") or context.get("recipientId")
        )
        if not recipient:
            return self._invalid_action(
                state,
                "send_notification",
                "recipient is required",
                "Who should receive the notification? Give an explicit tenant user or address.",
            )
        channel = str(context.get("channel") or "EMAIL").upper()
        if channel not in NOTIFICATION_CHANNELS:
            return self._invalid_action(
                state,
                "send_notification",
                f"unknown channel: {channel}",
                "That notification channel is not supported. Use EMAIL, SMS, PUSH, WEB or WEBHOOK.",
            )
        template_key = str(context.get("templateKey") or "notification")
        if template_key not in NOTIFICATION_TEMPLATES:
            return self._invalid_action(
                state,
                "send_notification",
                f"unknown templateKey: {template_key}",
                "That notification template is not registered. Pick a known template before "
                "I send.",
            )
        locale = str(context.get("locale") or "en").lower()
        if locale not in NOTIFICATION_LOCALES:
            return self._invalid_action(
                state,
                "send_notification",
                f"unsupported locale: {locale}",
                "That notification locale is not supported. Use en or tr.",
            )

        payload = {
            "recipient": str(recipient),
            "channel": channel,
            "templateKey": template_key,
            "locale": locale,
            "variables": context.get("variables") or {},
            "businessKey": context.get("businessKey"),
            # The idempotency key also dedupes the durable notification delivery.
            "dedupeKey": context.get("dedupeKey") or state.get("idempotency_key"),
        }
        if not state.get("confirm_high_risk"):
            state["requires_human_approval"] = True
            state["confidence"] = 0.8
            state["data"] = {**payload, "proposedAction": "send_notification"}
            state["answer"] = (
                "Sending a notification changes external state. Confirm the recipient, channel, "
                "template and locale; I will send it only after your confirmation."
            )
            return state

        call = await self.tools.invoke(
            "send_notification",
            {**payload, "idempotencyKey": state.get("idempotency_key")},
            state["security"],
            state.get("idempotency_key"),
        )
        answer = (
            "The notification was queued for delivery."
            if call.ok
            else f"The notification could not be sent: {call.error}"
        )
        return self._record(state, call, answer, data=call.result)

    async def _approval_assistance(self, state: AgentState) -> AgentState:
        """Two-step, hash-bound approval creation (issue #296).

        The first call only proposes. No domain tool runs until a second, explicitly confirmed call
        presents the proposal id and payload hash issued by the first response. A mismatched,
        expired, foreign-tenant or previously confirmed proposal never creates a second task.
        """
        context = state.get("context", {})
        workflow_instance_id = context.get("workflowInstanceId")
        if not workflow_instance_id:
            return self._record(
                state,
                ToolCall(name="create_approval", ok=False, error="workflowInstanceId is required"),
                "Open a workflow instance first so I can prepare an approval task.",
            )

        approval_payload = {
            "workflowInstanceId": str(workflow_instance_id),
            "title": context.get("title") or "Copilot approval request",
            "description": context.get("description") or state["message"],
            "assigneeId": context.get("assigneeId"),
        }
        security = state["security"]

        if not state.get("confirm_high_risk"):
            proposal = self.approval_proposals.propose(
                security, approval_payload, state.get("idempotency_key")
            )
            state["proposal"] = proposal.audit_record(PROPOSED)
            state["outcome"] = PROPOSED
            state["requires_human_approval"] = True
            state["confidence"] = 0.82
            state["data"] = {
                "workflowInstanceId": workflow_instance_id,
                "proposedAction": "create_approval",
                "proposalId": proposal.proposal_id,
                "proposalHash": proposal.proposal_hash,
                "expiresAt": proposal.expires_at,
            }
            state["answer"] = (
                "I can create this approval task, but a high-risk action is never auto-confirmed. "
                "Review the title, description and assignee, then confirm with the proposal id "
                "and hash below. Nothing has been created yet."
            )
            self.metrics.increment("copilot.hitl.proposed")
            return state

        proposal_id = context.get("proposalId")
        supplied_hash = context.get("proposalHash")
        if not proposal_id or not supplied_hash:
            return self._reject_proposal(
                state,
                "PROPOSAL_REQUIRED",
                "Confirmation requires the proposal id and payload hash issued by the proposal "
                "step. No approval task was created.",
            )
        proposal = self.approval_proposals.get(
            str(proposal_id), security.tenant_id, security.user_id
        )
        if proposal is None:
            return self._reject_proposal(
                state,
                "PROPOSAL_UNKNOWN_OR_EXPIRED",
                "That approval proposal is unknown, belongs to another caller, or has expired. "
                "No approval task was created; propose the approval again.",
            )
        expected_hash = payload_hash(approval_payload)
        if supplied_hash != proposal.proposal_hash or expected_hash != proposal.proposal_hash:
            return self._reject_proposal(
                state,
                "PROPOSAL_PAYLOAD_MISMATCH",
                "The confirmation does not match the proposed payload. No approval task was "
                "created; propose the approval again.",
            )

        state["proposal"] = proposal.audit_record(CONFIRMED)
        if proposal.status == CONFIRMED:
            state["outcome"] = CONFIRMED
            state["data"] = proposal.result
            state["confidence"] = 0.95
            state["answer"] = (
                "This approval was already confirmed for this proposal; the existing approval "
                "task is reused and no duplicate was created."
            )
            self.metrics.increment("copilot.hitl.confirmed_duplicate")
            return state

        call = await self.tools.invoke(
            "create_approval",
            {
                **approval_payload,
                # The proposal id is the idempotency key: a replayed confirmation can never
                # create a second approval task in the backend.
                "idempotencyKey": proposal.proposal_id,
            },
            security,
            proposal.proposal_id,
        )
        if call.ok:
            self.approval_proposals.mark_confirmed(proposal, call.result)
            state["outcome"] = CONFIRMED
            state["confidence"] = 0.95
            answer = "The approval task was created after explicit confirmation."
        else:
            state["outcome"] = "CONFIRM_FAILED"
            state["requires_human_approval"] = True
            answer = f"The approval task could not be created: {call.error}"
        self.metrics.increment("copilot.hitl.confirmed")
        return self._record(state, call, answer, data=call.result)
