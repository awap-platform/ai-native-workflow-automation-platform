"""Test-only security configuration.

The production default is fail-closed (``AI_LAYER_SERVICE_TOKEN`` is required). The contract tests
exercise the AI layer in isolation, so they opt into the explicit unauthenticated escape hatch.
Tests that assert the fail-closed behaviour monkeypatch the environment themselves.
"""

from __future__ import annotations

import os

os.environ.setdefault("AI_ALLOW_UNAUTHENTICATED", "true")
os.environ.pop("AI_LAYER_SERVICE_TOKEN", None)
