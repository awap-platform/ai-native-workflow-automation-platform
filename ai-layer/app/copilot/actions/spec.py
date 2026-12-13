"""Action metadata and the agent's planning state (issue 434).

One descriptor per action lives in ``registry.py``; this module owns the shared vocabulary so the
handlers and the agent can import it without a cycle.
"""

from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from typing import Any, TypedDict

from app.copilot.models import CopilotAction, SecurityContext
from app.copilot.tools import TOOL_PERMISSIONS

NOTIFICATION_CHANNELS = {"EMAIL", "SMS", "PUSH", "WEB", "WEBHOOK"}
NOTIFICATION_TEMPLATES = {
    "notification",
    "welcome",
    "task-assigned",
    "task-approved",
    "task-rejected",
    "task-completed",
    "task-escalated",
    "workflow-started",
    "workflow-completed",
    "workflow-failed",
    "workflow-paused",
    "workflow-resumed",
}
NOTIFICATION_LOCALES = {"en", "tr"}


class AgentState(TypedDict, total=False):
    message: str
    action: CopilotAction
    intent_matches: list[str]
    context: dict[str, Any]
    locale: str
    security: SecurityContext
    idempotency_key: str | None
    confirm_high_risk: bool
    # The server-issued proposal the caller presents to confirm a high-risk action (issue 536).
    proposal_id: str | None
    proposal_hash: str | None
    proposal: dict[str, Any]
    guardrail: dict[str, Any]
    retrieved: dict[str, Any]
    prompt: str
    prompt_key: str
    prompt_hash: str
    route: dict[str, Any]
    tool_calls: list[dict[str, Any]]
    warnings: list[dict[str, str]]
    citations: list[dict[str, Any]]
    data: Any
    answer: str
    confidence: float
    requires_human_approval: bool
    outcome: str
    llm_usage: Any
    provider: str | None
    fallback_reason: str | None


Handler = Callable[[AgentState], Awaitable[AgentState]]


@dataclass(frozen=True)
class ActionSpec:
    """Everything the agent needs to know about one action.

    ``handler`` is bound to the agent instance by ``registry.bind_actions``; ``handler_name`` is the
    method it points at, so the registry stays importable without the agent class.
    """

    action: CopilotAction
    handler_name: str
    high_risk: bool
    cacheable: bool
    prompt_key: str
    tools: frozenset[str]
    audit_only: bool = False
    handler: Handler | None = None

    @property
    def required_permissions(self) -> frozenset[str]:
        """Permissions implied by the tools this action may call."""
        return frozenset(
            permission for tool in self.tools if (permission := TOOL_PERMISSIONS.get(tool))
        )
