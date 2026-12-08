"""The Copilot action registry (issue 434).

Adding an action used to require coordinated edits in five places (the dispatch chain, two
module-level sets, the prompt mapping and the tool permissions), and forgetting one produced a
subtle bug such as a new high-risk action silently skipping HITL. ``SPECS`` is now the only source
of truth; ``HIGH_RISK_ACTIONS`` and ``CACHEABLE_ACTIONS`` are derived from it, and
``validate`` fails closed at startup when the registry and the rest of the system disagree.
"""

from __future__ import annotations

from dataclasses import replace
from typing import Any

from app.copilot.actions.spec import ActionSpec
from app.copilot.models import CopilotAction
from app.copilot.prompts import PROMPTS
from app.copilot.tools import TOOL_PERMISSIONS

SPECS: dict[CopilotAction, ActionSpec] = {
    spec.action: spec
    for spec in (
        ActionSpec(
            action=CopilotAction.CHAT,
            handler_name="_chat",
            high_risk=False,
            cacheable=True,
            prompt_key="chat",
            tools=frozenset({"audit_decision", "get_user"}),
        ),
        ActionSpec(
            action=CopilotAction.DISCOVER_WORKFLOW,
            handler_name="_discover_workflow",
            high_risk=False,
            cacheable=False,
            prompt_key="workflow_discovery",
            tools=frozenset({"find_workflow", "audit_decision"}),
        ),
        ActionSpec(
            action=CopilotAction.START_WORKFLOW,
            handler_name="_start_workflow",
            high_risk=True,
            cacheable=False,
            prompt_key="workflow_discovery",
            tools=frozenset({"find_workflow", "create_workflow_instance", "audit_decision"}),
        ),
        ActionSpec(
            action=CopilotAction.QUERY_TASKS,
            handler_name="_query_tasks",
            high_risk=False,
            cacheable=False,
            prompt_key="task_assistant",
            tools=frozenset({"query_tasks", "audit_decision"}),
        ),
        ActionSpec(
            action=CopilotAction.COMPLETE_TASK,
            handler_name="_complete_task",
            high_risk=True,
            cacheable=False,
            prompt_key="task_assistant",
            tools=frozenset({"complete_task", "audit_decision"}),
        ),
        ActionSpec(
            action=CopilotAction.ASSIGN_TASK,
            handler_name="_assign_task",
            high_risk=True,
            cacheable=False,
            prompt_key="assign_task",
            tools=frozenset({"find_user", "assign_task", "audit_decision"}),
        ),
        ActionSpec(
            action=CopilotAction.SEND_NOTIFICATION,
            handler_name="_send_notification",
            high_risk=True,
            cacheable=False,
            prompt_key="send_notification",
            tools=frozenset({"send_notification", "audit_decision"}),
        ),
        ActionSpec(
            action=CopilotAction.APPROVAL_ASSISTANCE,
            handler_name="_approval_assistance",
            high_risk=True,
            cacheable=False,
            prompt_key="approval_assistance",
            tools=frozenset({"create_approval", "audit_decision"}),
        ),
        ActionSpec(
            action=CopilotAction.KNOWLEDGE_SEARCH,
            handler_name="_knowledge_search",
            high_risk=False,
            cacheable=False,
            prompt_key="knowledge_search",
            tools=frozenset({"search_documents", "audit_decision"}),
        ),
    )
}

HIGH_RISK_ACTIONS = frozenset(action for action, spec in SPECS.items() if spec.high_risk)
CACHEABLE_ACTIONS = frozenset(action for action, spec in SPECS.items() if spec.cacheable)


def bind_actions(instance: Any) -> dict[CopilotAction, ActionSpec]:
    """Bind every handler to ``instance`` so the agent can call ``spec.handler(state)``."""
    return {
        action: replace(spec, handler=getattr(instance, spec.handler_name))
        for action, spec in SPECS.items()
    }


def validate(actions: dict[CopilotAction, ActionSpec]) -> None:
    """Fail closed when the registry drifts from the enum, the prompts or the tool permissions."""
    problems: list[str] = []
    missing = set(CopilotAction) - set(actions)
    if missing:
        problems.append(f"actions without a spec: {sorted(a.value for a in missing)}")
    seen_handlers: dict[str, str] = {}
    for action, spec in actions.items():
        if not callable(spec.handler):
            problems.append(f"'{action.value}' has no callable handler")
        if spec.prompt_key not in PROMPTS:
            problems.append(f"'{action.value}' points at an unknown prompt key {spec.prompt_key}")
        previous = seen_handlers.get(spec.handler_name)
        if previous is not None:
            problems.append(f"handlers '{previous}' and '{action.value}' share {spec.handler_name}")
        seen_handlers[spec.handler_name] = action.value
        for tool in spec.tools:
            if tool not in TOOL_PERMISSIONS:
                problems.append(f"'{action.value}' lists an unknown tool '{tool}'")
    used_tools = {tool for spec in actions.values() for tool in spec.tools}
    unused = set(TOOL_PERMISSIONS) - used_tools
    if unused:
        problems.append(f"tools not used by any action: {sorted(unused)}")
    for action, spec in actions.items():
        granted = set(spec.required_permissions)
        for tool in spec.tools:
            required = TOOL_PERMISSIONS.get(tool)
            if required is not None and required not in granted:
                problems.append(f"'{action.value}' cannot satisfy the permission for '{tool}'")
    if problems:
        raise RuntimeError("Copilot action registry is inconsistent: " + "; ".join(problems))
