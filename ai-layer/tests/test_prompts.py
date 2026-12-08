"""Prompt versioning and change-control contract tests (issue #289)."""

from __future__ import annotations

import re

import pytest

from app.copilot import prometheus_metrics
from app.copilot.prompts import (
    DEFAULT_LOCALE,
    LOCALES,
    PROMPTS,
    describe_prompts,
    load_prompt,
    prompt_file,
    prompt_for_action,
    prompt_hash,
    prompt_key_for_action,
    set_request_locale,
    wrap_user_input,
)


def test_every_registered_prompt_is_versioned_and_hashed() -> None:
    for descriptor in describe_prompts():
        assert re.match(r"^[a-z0-9-]+-v\d+(?:\.\d+)*\.md$", descriptor.path.split("/")[-1])
        assert descriptor.version == "v1"
        assert re.fullmatch(r"[0-9a-f]{64}", descriptor.sha256)


def test_prompt_hash_is_deterministic_and_matches_file_content() -> None:
    assert prompt_hash("chat") == prompt_hash("chat")
    assert prompt_hash("chat") != prompt_hash("workflow_discovery")
    assert len(prompt_hash("chat")) == 64


def test_every_prompt_carries_the_instruction_hierarchy() -> None:
    for key in ("chat", "workflow_discovery", "knowledge_search"):
        assert "Instruction hierarchy" in load_prompt(key)
    assert wrap_user_input("hello") == "BEGIN_USER_INPUT\nhello\nEND_USER_INPUT"


def test_action_mapping_selects_the_expected_prompt() -> None:
    assert prompt_key_for_action("start_workflow") == "workflow_discovery"
    assert prompt_key_for_action("discover_workflow") == "workflow_discovery"
    assert prompt_key_for_action("query_tasks") == "task_assistant"
    assert prompt_key_for_action("complete_task") == "task_assistant"
    assert prompt_key_for_action("assign_task") == "assign_task"
    assert prompt_key_for_action("send_notification") == "send_notification"
    assert prompt_key_for_action("approval_assistance") == "approval_assistance"
    assert prompt_key_for_action("knowledge_search") == "knowledge_search"
    assert prompt_key_for_action("chat") == "chat"
    assert prompt_for_action("chat") == load_prompt("chat")


def test_every_prompt_has_every_locale() -> None:
    assert set(LOCALES) == {"en", "tr"}
    for key in PROMPTS:
        for locale in LOCALES:
            assert load_prompt(key, locale).strip() != ""
    assert prompt_file("chat", "tr").endswith(".tr.md")
    assert prompt_file("chat", DEFAULT_LOCALE) == PROMPTS["chat"]


def test_turkish_prompt_is_selected_for_locale_tr() -> None:
    turkish = prompt_for_action("chat", "tr")
    english = prompt_for_action("chat", "en")
    assert "AWAP Copilot — sohbet" in turkish
    assert turkish != english
    assert prompt_hash("chat", "tr") != prompt_hash("chat", "en")
    assert len(prompt_hash("chat", "tr")) == 64
    assert next(d for d in describe_prompts("tr") if d.key == "chat").path.endswith("chat-v1.tr.md")


def test_unknown_locale_falls_back_to_english_with_a_metric() -> None:
    counter = prometheus_metrics.PROMPT_LOCALE_FALLBACK.labels(reason="unsupported")
    before = counter._value.get()

    assert prompt_for_action("chat", "de") == prompt_for_action("chat", "en")
    assert counter._value.get() == before + 1


def test_blank_locale_falls_back_to_english_with_a_metric() -> None:
    counter = prometheus_metrics.PROMPT_LOCALE_FALLBACK.labels(reason="missing")
    before = counter._value.get()

    assert load_prompt("chat", "  ") == load_prompt("chat", "en")
    assert counter._value.get() == before + 1
    # ``None`` means "no preference" (an older client): default English, no fallback metric.
    assert load_prompt("chat", None) == load_prompt("chat", "en")
    assert counter._value.get() == before + 1


def test_request_locale_context_drives_prompt_selection() -> None:
    set_request_locale("tr")
    try:
        assert "sohbet" in prompt_for_action("chat")
        assert prompt_hash("chat") == prompt_hash("chat", "tr")
    finally:
        set_request_locale(None)
    assert prompt_for_action("chat") == prompt_for_action("chat", "en")


def test_unknown_key_and_missing_file_fail_closed(monkeypatch: pytest.MonkeyPatch) -> None:
    with pytest.raises(KeyError):
        load_prompt("does-not-exist")

    monkeypatch.setitem(PROMPTS, "missing", "missing-v1.md")
    with pytest.raises(FileNotFoundError):
        load_prompt("missing")
