"""Copilot action handler group: notifications (issue 434)."""

from __future__ import annotations

from app.copilot.actions.spec import (
    NOTIFICATION_CHANNELS,
    NOTIFICATION_LOCALES,
    NOTIFICATION_TEMPLATES,
    AgentState,
)
from app.copilot.models import ToolCall


class NotificationActions:
    async def _send_notification(self, state: AgentState) -> AgentState:
        """Validate, dedupe and confirm a notification before sending it (issue 297)."""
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
            # The proposal id also dedupes the durable notification delivery.
            "dedupeKey": context.get("dedupeKey") or state.get("idempotency_key"),
        }
        # Every field above is part of the proposal hash: an edited recipient, channel, template,
        # locale or variable set cannot be confirmed with the preview's proposal (issue 536).
        proposal = self._authorize_high_risk(
            state,
            proposed_action="send_notification",
            tool_payload=payload,
            preview=payload,
            preview_answer=(
                "Sending a notification changes external state. Confirm the recipient, channel, "
                "template and locale; I will send it only after your confirmation."
            ),
        )
        if proposal is None:
            return state

        call = await self.tools.invoke(
            "send_notification",
            {**payload, "idempotencyKey": self._execution_key(state, proposal)},
            state["security"],
            self._execution_key(state, proposal),
        )
        return self._settle_proposal(
            state,
            proposal,
            call,
            success_answer="The notification was queued for delivery.",
            failure_answer=f"The notification could not be sent: {call.error}",
        )

    async def _approval_assistance(self, state: AgentState) -> AgentState:
        """Two-step, hash-bound approval creation (issue 296).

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
        proposal = self._authorize_high_risk(
            state,
            proposed_action="create_approval",
            tool_payload=approval_payload,
            preview={"workflowInstanceId": workflow_instance_id},
            preview_answer=(
                "I can create this approval task, but a high-risk action is never auto-confirmed. "
                "Review the title, description and assignee, then confirm with the proposal id "
                "and hash below. Nothing has been created yet."
            ),
            confidence=0.82,
        )
        if proposal is None:
            return state
        call = await self.tools.invoke(
            "create_approval",
            {
                **approval_payload,
                # The proposal id is the idempotency key: a replayed confirmation can never
                # create a second approval task in the backend.
                "idempotencyKey": proposal.proposal_id,
            },
            state["security"],
            proposal.proposal_id,
        )
        return self._settle_proposal(
            state,
            proposal,
            call,
            success_answer="The approval task was created after explicit confirmation.",
            failure_answer=f"The approval task could not be created: {call.error}",
        )
