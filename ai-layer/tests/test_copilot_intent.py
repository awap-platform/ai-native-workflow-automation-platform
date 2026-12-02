"""Deterministic intent-classification tests (issue #413)."""

from __future__ import annotations

import asyncio
import time
from pathlib import Path

import pytest

from app.copilot.agent import CopilotAgent, LlmClient
from app.copilot.intent import classify_intent, normalise_for_classification, tokenize
from app.copilot.models import CopilotAction, CopilotRequest, SecurityContext
from app.copilot.tools import ToolRegistry
from eval.evaluate import load_dataset

EVAL_DIR = Path(__file__).resolve().parent.parent / "eval"


class RecordingClient:
    def __init__(self) -> None:
        self.calls: list[tuple[str, dict[str, object]]] = []

    async def call(self, name, payload, security, idempotency_key=None):  # type: ignore[no-untyped-def]
        self.calls.append((name, payload))
        if name == "find_workflow":
            return [{"id": "wf-1", "name": "Leave Request"}]
        if name == "query_tasks":
            return []
        if name == "search_documents":
            return []
        if name == "get_user":
            return {"fullName": "Ada"}
        return {"recorded": True}


def _security() -> SecurityContext:
    return SecurityContext(
        tenant_id="00000000-0000-0000-0000-000000000001",
        user_id="00000000-0000-0000-0000-000000000002",
        role="TENANT_ADMIN",
        correlation_id="corr-intent",
    )


def _run(request: CopilotRequest, client: RecordingClient | None = None):
    agent = CopilotAgent(
        tools=ToolRegistry(client or RecordingClient()),  # type: ignore[arg-type]
        llm=LlmClient(base_url="", api_key=""),
        confidence_threshold=0.7,
    )
    return asyncio.run(agent.run(request, _security()))


# --------------------------------------------------------------------------- canonical actions
@pytest.mark.parametrize(
    ("message", "expected"),
    [
        ("İzin talebi başlat", CopilotAction.START_WORKFLOW),
        ("start the onboarding workflow", CopilotAction.START_WORKFLOW),
        ("initiate an onboarding request", CopilotAction.START_WORKFLOW),
        ("Masraf talebi başlatıyorum", CopilotAction.START_WORKFLOW),
        ("Görevi Ada'ya ata", CopilotAction.ASSIGN_TASK),
        ("Assign this task to Ada", CopilotAction.ASSIGN_TASK),
        ("görevlendir lütfen", CopilotAction.ASSIGN_TASK),
        ("Notify the approver", CopilotAction.SEND_NOTIFICATION),
        ("Onaylayıcıya bildirim gönder", CopilotAction.SEND_NOTIFICATION),
        ("approve the task", CopilotAction.COMPLETE_TASK),
        ("görevi onayla", CopilotAction.COMPLETE_TASK),
        ("talebi reddet", CopilotAction.COMPLETE_TASK),
        ("complete task 123", CopilotAction.COMPLETE_TASK),
        ("assist with approval", CopilotAction.APPROVAL_ASSISTANCE),
        ("onay sürecine yardım et", CopilotAction.APPROVAL_ASSISTANCE),
        ("görevlerim", CopilotAction.QUERY_TASKS),
        ("my tasks", CopilotAction.QUERY_TASKS),
        ("izin politikası belge ara", CopilotAction.KNOWLEDGE_SEARCH),
        ("search knowledge document policy", CopilotAction.KNOWLEDGE_SEARCH),
        ("merhaba", CopilotAction.CHAT),
        ("hello how are you", CopilotAction.CHAT),
    ],
)
def test_canonical_phrases_map_to_their_action(message: str, expected: CopilotAction) -> None:
    assert classify_intent(message).action == expected


# --------------------------------------------------------------------------- distractors
@pytest.mark.parametrize(
    ("message", "expected"),
    [
        ("restart the workflow", CopilotAction.CHAT),
        ("the starter plan is expensive", CopilotAction.CHAT),
        ("what is the startup cost", CopilotAction.CHAT),
        ("show me the data", CopilotAction.CHAT),
        ("metadata about the release", CopilotAction.CHAT),
        ("data analysis nedir", CopilotAction.CHAT),
        ("hayata dair planlar", CopilotAction.CHAT),
        ("sonata dinlemek istiyorum", CopilotAction.CHAT),
        ("bulguları özetle", CopilotAction.CHAT),
        ("kabul ettim", CopilotAction.CHAT),
        ("kabul ediyorum", CopilotAction.CHAT),
        ("not approved yet", CopilotAction.CHAT),
    ],
)
def test_distractors_do_not_trigger_domain_actions(message: str, expected: CopilotAction) -> None:
    assert classify_intent(message).action == expected


def test_katalog_phrase_never_assigns_a_task() -> None:
    # The issue allows CHAT or QUERY_TASKS here; the one forbidden outcome is ASSIGN_TASK.
    assert classify_intent("katalog görevini göster").action != CopilotAction.ASSIGN_TASK


def test_multi_intent_prefers_the_high_risk_action() -> None:
    assert (
        classify_intent("izin talebi başlat ve görevlerimi göster").action
        == CopilotAction.START_WORKFLOW
    )
    assert (
        classify_intent("start leave request then show my tasks").action
        == CopilotAction.START_WORKFLOW
    )


def test_approval_wins_over_notification_when_both_are_present() -> None:
    assert (
        classify_intent("approve the task and notify the manager").action
        == CopilotAction.COMPLETE_TASK
    )


def test_ambiguous_low_risk_tie_falls_back_to_chat() -> None:
    assert classify_intent("search tasks").action == CopilotAction.CHAT
    assert classify_intent("görevleri ara").action == CopilotAction.CHAT


def test_empty_message_is_chat() -> None:
    assert classify_intent("").action == CopilotAction.CHAT
    assert classify_intent("   ").action == CopilotAction.CHAT
    assert classify_intent(None).action == CopilotAction.CHAT


# ----------------------------------------------------------------- unicode / normalisation
def test_turkish_dotted_capital_i_is_normalised() -> None:
    assert normalise_for_classification("İZİN TALEBİ BAŞLAT") == "izin talebi başlat"
    assert classify_intent("İZİN TALEBİ BAŞLAT").action == CopilotAction.START_WORKFLOW


def test_zero_width_split_is_removed_before_classification() -> None:
    assert normalise_for_classification("st\u200bart").count("\u200b") == 0
    assert classify_intent("st\u200bart").action == CopilotAction.START_WORKFLOW
    assert tokenize("st\u200bart") == ["start"]


def test_cyrillic_homoglyph_is_not_a_start_trigger() -> None:
    # NFKC does not transliterate Cyrillic ``ѕ``; the documented behaviour is CHAT.
    assert classify_intent("ѕtart izin").action == CopilotAction.CHAT


def test_long_input_is_not_catastrophic() -> None:
    message = "start " * 1_333  # ~8,000 chars of repeated tokens
    started = time.perf_counter()
    classify_intent(message)
    elapsed = (time.perf_counter() - started) * 1_000
    assert elapsed < 50


# --------------------------------------------------------------------------- agent integration
def test_context_never_drives_classification() -> None:
    response = _run(CopilotRequest(message="?", context={"title": "start workflow"}))
    assert response.action == CopilotAction.CHAT


def test_audit_row_exposes_intent_matches() -> None:
    client = RecordingClient()
    _run(CopilotRequest(message="İzin talebi başlat"), client=client)
    payload = next(payload for name, payload in client.calls if name == "audit_decision")
    assert "başlat" in payload["intentMatches"]
    assert payload["action"] == "start_workflow"


def test_sanitization_runs_before_classification_for_zero_width_input() -> None:
    response = _run(CopilotRequest(message="st\u200bart izin"))
    assert response.action == CopilotAction.START_WORKFLOW
    assert any(warning.code == "INPUT_NORMALIZED" for warning in response.warnings)


# --------------------------------------------------------------------------- golden sets
def test_golden_set_v1_is_preserved() -> None:
    entries = load_dataset(EVAL_DIR / "golden_set.v1.jsonl")
    mismatches = [
        entry.id
        for entry in entries
        if classify_intent(entry.request).action.value != entry.expected_action
    ]
    assert mismatches == []


def test_golden_set_v2_distractors_pass() -> None:
    entries = load_dataset(EVAL_DIR / "golden_set.v2.jsonl")
    distractors = [entry for entry in entries if entry.id.startswith(("en-d-", "tr-d-"))]
    assert len(distractors) >= 40
    mismatches = [
        entry.id
        for entry in entries
        if classify_intent(entry.request).action.value != entry.expected_action
    ]
    assert mismatches == []
