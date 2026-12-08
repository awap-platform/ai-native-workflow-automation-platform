"""Copilot action handlers (issue 434).

Each action group lives in its own module; this module composes them into the mixin the agent
inherits. ``self`` is always a ``CopilotAgent`` and this package never imports it (no cycle).
"""

from __future__ import annotations

from app.copilot.actions.chat import ChatActions
from app.copilot.actions.common import CommonActionHelpers
from app.copilot.actions.notifications import NotificationActions
from app.copilot.actions.tasks import TaskActions
from app.copilot.actions.workflows import WorkflowActions


class ActionHandlers(
    CommonActionHelpers,
    WorkflowActions,
    TaskActions,
    NotificationActions,
    ChatActions,
):
    """Composite mixin: one handler per CopilotAction in the registry."""
