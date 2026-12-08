"""Copilot action layer (issue 434): metadata, handlers and the registry."""

from app.copilot.actions.registry import CACHEABLE_ACTIONS, HIGH_RISK_ACTIONS, SPECS, validate
from app.copilot.actions.spec import ActionSpec, AgentState

__all__ = [
    "ActionSpec",
    "AgentState",
    "CACHEABLE_ACTIONS",
    "HIGH_RISK_ACTIONS",
    "SPECS",
    "validate",
]
