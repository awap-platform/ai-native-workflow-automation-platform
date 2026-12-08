"""Action registry contract tests (issue 434).

One source of truth: every action has a spec, the derived sets match the previous literals, every
handler exists, every prompt and tool is known, and validation fails closed on drift.
"""

from __future__ import annotations

from dataclasses import replace

import pytest

from app.copilot.actions.registry import (
    CACHEABLE_ACTIONS,
    HIGH_RISK_ACTIONS,
    SPECS,
    bind_actions,
    validate,
)
from app.copilot.agent import CopilotAgent
from app.copilot.models import CopilotAction
from app.copilot.prompts import PROMPTS
from app.copilot.tools import TOOL_PERMISSIONS


def test_every_action_has_a_spec() -> None:
    assert set(SPECS) == set(CopilotAction)


def test_derived_high_risk_set_equals_the_previous_literal() -> None:
    assert HIGH_RISK_ACTIONS == {
        CopilotAction.START_WORKFLOW,
        CopilotAction.COMPLETE_TASK,
        CopilotAction.ASSIGN_TASK,
        CopilotAction.SEND_NOTIFICATION,
        CopilotAction.APPROVAL_ASSISTANCE,
    }


def test_only_chat_is_cacheable() -> None:
    assert CACHEABLE_ACTIONS == {CopilotAction.CHAT}


def test_every_spec_has_a_handler_prompt_and_tools() -> None:
    for action, spec in SPECS.items():
        assert callable(getattr(CopilotAgent, spec.handler_name)), action
        assert spec.prompt_key in PROMPTS, action
        assert spec.tools, action


def test_every_tool_permission_is_used_by_an_action() -> None:
    used = {tool for spec in SPECS.values() for tool in spec.tools}
    assert set(TOOL_PERMISSIONS) - used == set()


def test_required_permissions_cover_every_state_changing_tool() -> None:
    for spec in SPECS.values():
        for tool in spec.tools:
            permission = TOOL_PERMISSIONS[tool]
            if permission is not None:
                assert permission in spec.required_permissions


def test_bound_registry_has_a_callable_per_action() -> None:
    agent = CopilotAgent()
    actions = bind_actions(agent)
    for action, spec in actions.items():
        assert callable(spec.handler), action
    validate(actions)


def test_validation_fails_when_an_action_is_missing() -> None:
    actions = bind_actions(CopilotAgent())
    del actions[CopilotAction.CHAT]
    with pytest.raises(RuntimeError, match="actions without a spec"):
        validate(actions)


def test_validation_fails_on_an_unknown_prompt_key() -> None:
    actions = bind_actions(CopilotAgent())
    actions[CopilotAction.CHAT] = replace(actions[CopilotAction.CHAT], prompt_key="missing")
    with pytest.raises(RuntimeError, match="unknown prompt key"):
        validate(actions)


def test_validation_fails_on_an_unknown_tool() -> None:
    actions = bind_actions(CopilotAgent())
    actions[CopilotAction.CHAT] = replace(
        actions[CopilotAction.CHAT],
        tools=actions[CopilotAction.CHAT].tools | {"not_a_tool"},
    )
    with pytest.raises(RuntimeError, match="unknown tool"):
        validate(actions)


def test_validation_fails_when_a_tool_is_unused() -> None:
    actions = bind_actions(CopilotAgent())
    chat = actions[CopilotAction.CHAT]
    actions[CopilotAction.CHAT] = replace(chat, tools=chat.tools - {"get_user"})
    with pytest.raises(RuntimeError, match="tools not used by any action"):
        validate(actions)


def test_validation_fails_on_two_actions_sharing_a_handler() -> None:
    actions = bind_actions(CopilotAgent())
    actions[CopilotAction.QUERY_TASKS] = replace(
        actions[CopilotAction.QUERY_TASKS],
        handler_name=actions[CopilotAction.CHAT].handler_name,
        handler=actions[CopilotAction.CHAT].handler,
    )
    with pytest.raises(RuntimeError, match="share _chat"):
        validate(actions)


def test_agent_exposes_the_same_registry_it_dispatches_through() -> None:
    agent = CopilotAgent()
    assert set(agent.actions) == set(CopilotAction)
    assert all(spec.handler is not None for spec in agent.actions.values())
