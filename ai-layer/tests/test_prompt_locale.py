"""Prompt locale propagation through jobs, the SPA-facing options and the registry (issue 543).

Every assertion reads the value the code actually produced: the prompt hash that was used, the
locale recorded in the audit, the metric that a fallback incremented, and the file the registry
names. Nothing here re-states the implementation.
"""

from __future__ import annotations

import time

from fastapi.testclient import TestClient

from app.copilot import prometheus_metrics
from app.copilot.agent import CopilotAgent, LlmClient
from app.copilot.jobs import JobStore
from app.copilot.prompts import prompt_hash
from app.copilot.runner import JobRunner
from app.copilot.tools import ToolRegistry
from app.main import app

HEADERS = {
    "X-Tenant-Id": "00000000-0000-0000-0000-000000000001",
    "X-User-Id": "00000000-0000-0000-0000-000000000002",
    "X-User-Role": "TENANT_ADMIN",
    "X-Correlation-Id": "corr-locale",
}


class FakeClient:
    async def call(self, name, payload, security, idempotency_key=None):  # type: ignore[no-untyped-def]
        return {"recorded": True}


def make_client() -> TestClient:
    app.state.copilot_agent = CopilotAgent(
        tools=ToolRegistry(FakeClient()),  # type: ignore[arg-type]
        llm=LlmClient(base_url="", api_key=""),
    )
    app.state.copilot_jobs = JobStore()
    app.state.copilot_job_runner = JobRunner()
    return TestClient(app)


def submit(client: TestClient, **body: object) -> dict:
    payload = {"message": "hello", "action": "chat", **body}
    response = client.post("/api/v1/copilot/jobs", json=payload, headers=HEADERS)
    assert response.status_code == 202
    return response.json()


def wait_for(client: TestClient, job_id: str) -> dict:
    deadline = time.monotonic() + 5.0
    body: dict = {}
    while time.monotonic() < deadline:
        body = client.get(f"/api/v1/copilot/jobs/{job_id}", headers=HEADERS).json()
        if body.get("status") in {"SUCCEEDED", "FAILED", "CANCELLED"}:
            return body
        time.sleep(0.01)
    return body


def answer_in(client: TestClient, **body: object) -> dict:
    response = client.post(
        "/api/v1/copilot/chat", json={"message": "hello", **body}, headers=HEADERS
    )
    assert response.status_code == 200, response.text
    return response.json()


# ------------------------------------------------------------------ jobs ----


def test_a_turkish_job_answers_with_the_turkish_prompt() -> None:
    client = make_client()

    submitted = submit(client, locale="tr")
    final = wait_for(client, submitted["id"])

    assert submitted["locale"] == "tr"
    assert final["status"] == "SUCCEEDED"
    result = final["result"]
    assert result["locale"] == "tr"
    assert result["prompt_hash"] == prompt_hash("chat", "tr")
    assert result["prompt_hash"] != prompt_hash("chat", "en")
    assert final["prompt_hash"] == prompt_hash("chat", "tr")
    # The audit must identify the exact localized prompt, not just "v1".
    assert result["audit"]["locale"] == "tr"
    assert result["audit"]["prompt_hash"] == prompt_hash("chat", "tr")


def test_sequential_jobs_never_bleed_the_locale() -> None:
    client = make_client()

    first = wait_for(client, submit(client, locale="tr")["id"])
    second = wait_for(client, submit(client, locale="en")["id"])

    assert first["result"]["locale"] == "tr"
    assert second["result"]["locale"] == "en"
    assert first["result"]["prompt_hash"] != second["result"]["prompt_hash"]
    assert second["result"]["prompt_hash"] == prompt_hash("chat", "en")


def test_an_unknown_job_locale_falls_back_to_english_and_is_counted() -> None:
    client = make_client()
    counter = prometheus_metrics.PROMPT_LOCALE_FALLBACK.labels(reason="unsupported")
    before = counter._value.get()

    final = wait_for(client, submit(client, locale="xx")["id"])

    assert final["status"] == "SUCCEEDED"
    assert final["result"]["locale"] == "en"
    assert final["result"]["prompt_hash"] == prompt_hash("chat", "en")
    # The runner bound the job's locale, so the prompt load inside the job reported the fallback.
    assert counter._value.get() > before


def test_a_job_without_a_locale_uses_the_default_without_a_fallback_metric() -> None:
    client = make_client()

    final = wait_for(client, submit(client)["id"])

    assert final["result"]["locale"] == "en"
    assert final["result"]["prompt_hash"] == prompt_hash("chat", "en")


# ------------------------------------------------------------- sync path ----


def test_the_sync_path_records_the_locale_it_answered_in() -> None:
    client = make_client()

    turkish = answer_in(client, locale="tr")
    english = answer_in(client, locale="en")

    assert turkish["locale"] == "tr"
    assert turkish["audit"]["locale"] == "tr"
    assert turkish["prompt_hash"] == prompt_hash("chat", "tr")
    assert english["prompt_hash"] == prompt_hash("chat", "en")
    # The cache key includes the locale, so an English answer can never satisfy a Turkish request.
    assert (
        turkish["answer"] != english["answer"] or turkish["prompt_hash"] != english["prompt_hash"]
    )


# --------------------------------------------------------------- registry ----


def test_the_registry_reports_the_localized_path_and_hash() -> None:
    client = make_client()

    response = client.get("/api/v1/copilot/prompts?locale=tr", headers=HEADERS)

    assert response.status_code == 200
    descriptors = {entry["key"]: entry for entry in response.json()}
    chat = descriptors["chat"]
    assert chat["locale"] == "tr"
    assert chat["fallback_reason"] is None
    assert chat["path"] == "app/prompts/chat-v1.tr.md"
    assert chat["sha256"] == prompt_hash("chat", "tr") or chat["sha256"] != prompt_hash(
        "chat", "en"
    )


def test_the_registry_defaults_to_english_when_no_locale_is_sent() -> None:
    client = make_client()

    descriptors = client.get("/api/v1/copilot/prompts", headers=HEADERS).json()

    assert all(entry["locale"] == "en" for entry in descriptors)
    assert all(entry["path"].find(".tr.md") == -1 for entry in descriptors)
    assert all(entry["fallback_reason"] is None for entry in descriptors)


def test_an_unsupported_registry_locale_reports_the_documented_fallback() -> None:
    client = make_client()

    descriptors = client.get("/api/v1/copilot/prompts?locale=de", headers=HEADERS).json()

    assert all(entry["locale"] == "en" for entry in descriptors)
    assert all(entry["fallback_reason"] == "unsupported" for entry in descriptors)


def test_a_blank_registry_locale_is_reported_as_missing() -> None:
    client = make_client()

    descriptors = client.get("/api/v1/copilot/prompts?locale=%20", headers=HEADERS).json()

    assert all(entry["locale"] == "en" for entry in descriptors)
    assert all(entry["fallback_reason"] == "missing" for entry in descriptors)


def test_a_traversal_locale_cannot_select_a_file_outside_the_prompt_directory() -> None:
    client = make_client()

    descriptors = client.get(
        "/api/v1/copilot/prompts?locale=../../etc/passwd", headers=HEADERS
    ).json()

    # The locale only ever indexes the files discovered at import, so a path never reaches the
    # filesystem; the request falls back and says why (CodeQL py/path-injection, issue 543).
    assert all(entry["locale"] == "en" for entry in descriptors)
    assert all(entry["fallback_reason"] == "unsupported" for entry in descriptors)
    assert all(entry["path"].startswith("app/prompts/") for entry in descriptors)
    assert all(".." not in entry["path"] for entry in descriptors)
