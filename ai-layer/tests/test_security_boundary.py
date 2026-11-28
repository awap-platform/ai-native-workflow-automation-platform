"""Trust-boundary tests for the AI layer (issue #401)."""

from __future__ import annotations

import asyncio

import httpx
import pytest
from fastapi.testclient import TestClient

from app.config import validate_security_configuration
from app.copilot.models import SecurityContext
from app.copilot.tools import BackendToolClient, sanitize_tool_error
from app.main import app

HEADERS = {
    "X-Tenant-Id": "00000000-0000-0000-0000-000000000001",
    "X-User-Id": "00000000-0000-0000-0000-000000000002",
    "X-User-Role": "TENANT_ADMIN",
}


def test_a_missing_service_token_is_rejected_when_the_test_hatch_is_off(monkeypatch) -> None:
    monkeypatch.delenv("AI_LAYER_SERVICE_TOKEN", raising=False)
    monkeypatch.delenv("AI_ALLOW_UNAUTHENTICATED", raising=False)

    response = TestClient(app).post("/api/v1/copilot/chat", json={"message": "hi"}, headers=HEADERS)

    assert response.status_code == 401


def test_a_wrong_service_token_is_rejected(monkeypatch) -> None:
    monkeypatch.setenv("AI_LAYER_SERVICE_TOKEN", "expected")
    monkeypatch.delenv("AI_ALLOW_UNAUTHENTICATED", raising=False)
    headers = {**HEADERS, "X-Ai-Service-Token": "wrong"}

    response = TestClient(app).post("/api/v1/copilot/chat", json={"message": "hi"}, headers=headers)

    assert response.status_code == 401


def test_startup_refuses_to_run_without_a_service_token(monkeypatch) -> None:
    monkeypatch.delenv("AI_LAYER_SERVICE_TOKEN", raising=False)
    monkeypatch.delenv("AI_ALLOW_UNAUTHENTICATED", raising=False)

    with pytest.raises(RuntimeError, match="AI_LAYER_SERVICE_TOKEN is required"):
        validate_security_configuration()


def test_the_test_hatch_is_explicit(monkeypatch) -> None:
    monkeypatch.delenv("AI_LAYER_SERVICE_TOKEN", raising=False)
    monkeypatch.setenv("AI_ALLOW_UNAUTHENTICATED", "true")

    validate_security_configuration()


def test_actor_token_is_forwarded_but_never_minted_locally() -> None:
    client = BackendToolClient(service_token="svc")
    security = SecurityContext(
        tenant_id="tenant",
        user_id="user",
        role="EMPLOYEE",
        actor_token="v1.123.nonce.signature",
    )

    headers = client._headers(security, None)

    assert headers["X-Ai-Actor-Token"] == "v1.123.nonce.signature"
    assert headers["X-Ai-Service-Token"] == "svc"


def test_stateful_tool_calls_get_an_idempotency_key() -> None:
    seen: dict[str, str] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["idempotency"] = request.headers.get("Idempotency-Key", "")
        return httpx.Response(200, json={"ok": True})

    client = BackendToolClient(
        service_token="svc", transport=httpx.MockTransport(handler)
    )
    security = SecurityContext(tenant_id="t", user_id="u", role="TENANT_ADMIN")

    asyncio.run(client.call("complete_task", {}, security))

    assert seen["idempotency"]


def test_tool_errors_strip_control_characters() -> None:
    assert "\n" not in sanitize_tool_error("line1\nline2\x00")
    assert sanitize_tool_error("x" * 800).__len__() == 500
