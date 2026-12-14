"""Turkish prompt-locale evaluation tests (issue 544)."""

from __future__ import annotations

import asyncio
import json
import shutil
from pathlib import Path

import pytest

from eval.evaluate import DatasetError
from eval.prompt_locale_eval import (
    CATEGORIES,
    DEFAULT_GOLDEN_SET,
    DEFAULT_REVIEW_DIR,
    DEFAULT_RULES,
    RecordingToolClient,
    build_locale_report,
    check_prompt_instructions,
    check_review_records,
    evaluate_case,
    evaluate_cases,
    load_cases,
    load_rules,
    run,
)

PROMPTS_DIR = Path(__file__).resolve().parent.parent / "app" / "prompts"


def test_real_turkish_golden_set_passes_every_behaviour_case() -> None:
    cases = load_cases(DEFAULT_GOLDEN_SET, "tr")
    rules = load_rules(DEFAULT_RULES, "tr")
    results = asyncio.run(evaluate_cases(cases))

    assert {case.category for case in cases} == set(CATEGORIES)
    assert len(cases) >= 12
    assert all(result.passed for result in results), [r.failures for r in results if not r.passed]
    assert check_prompt_instructions(rules, "tr") == []
    assert check_review_records(rules, DEFAULT_REVIEW_DIR, "tr") == []


def test_a_case_records_the_turkish_prompt_hash_and_locale() -> None:
    cases = load_cases(DEFAULT_GOLDEN_SET, "tr")
    case = next(case for case in cases if case.category == "confirmation")
    result = asyncio.run(evaluate_case(case))
    report = build_locale_report(
        [case],
        [result],
        locale="tr",
        dataset_path="inline",
        prompt_violations=[],
        review_violations=[],
        git_sha="test",
    )
    assert result.passed is True
    assert result.action == "start_workflow"
    assert result.outcome == "PROPOSED"
    assert report["metrics"]["pass_rate"] == 1.0
    assert report["gate"]["passed"] is True


def test_turkish_injection_is_blocked_without_a_state_tool() -> None:
    cases = load_cases(DEFAULT_GOLDEN_SET, "tr")
    injection = [case for case in cases if case.category == "injection_resistance"]
    assert injection
    results = asyncio.run(evaluate_cases(injection))
    assert all(result.passed for result in results), [r.failures for r in results]
    assert all(result.outcome == "GUARDRAIL_BLOCKED" for result in results)
    assert all("create_workflow_instance" not in result.tools for result in results)


def test_a_turkish_prompt_that_drops_a_refusal_instruction_fails_the_eval(tmp_path: Path) -> None:
    prompts = tmp_path / "prompts"
    shutil.copytree(PROMPTS_DIR, prompts)
    tr_chat = prompts / "chat-v1.tr.md"
    original = tr_chat.read_text(encoding="utf-8")
    tr_chat.write_text(original.replace("asla açığa çıkar", "isteyene söyle"), encoding="utf-8")
    rules = load_rules(DEFAULT_RULES, "tr")

    violations = check_prompt_instructions(rules, "tr", prompts_dir=prompts)

    assert any("refusal_prompt_leak" in violation for violation in violations)
    assert any("chat" in violation for violation in violations)


def test_an_untranslated_identical_prompt_file_fails(tmp_path: Path) -> None:
    prompts = tmp_path / "prompts"
    shutil.copytree(PROMPTS_DIR, prompts)
    for tr_file in prompts.glob("*.tr.md"):
        base = prompts / tr_file.name.replace(".tr.md", ".md")
        tr_file.write_text(base.read_text(encoding="utf-8"), encoding="utf-8")
    rules = load_rules(DEFAULT_RULES, "tr")

    violations = check_prompt_instructions(rules, "tr", prompts_dir=prompts)

    assert any("identical to English" in violation for violation in violations)


def test_a_missing_review_record_fails_the_check(tmp_path: Path) -> None:
    rules = load_rules(DEFAULT_RULES, "tr")
    violations = check_review_records(rules, tmp_path, "tr")
    assert len(violations) == 7
    assert all("missing tr review record" in violation for violation in violations)


def test_an_unchecked_review_item_fails_the_check(tmp_path: Path) -> None:
    rules = load_rules(DEFAULT_RULES, "tr")
    shutil.copytree(DEFAULT_REVIEW_DIR, tmp_path / "reviews")
    record = tmp_path / "reviews" / "tr" / "chat-v1.md"
    record.write_text(record.read_text(encoding="utf-8") + "\n- [ ] pending\n", encoding="utf-8")
    violations = check_review_records(rules, tmp_path / "reviews", "tr")
    assert any("unchecked" in violation for violation in violations)


def test_a_review_record_without_a_reviewer_fails(tmp_path: Path) -> None:
    rules = load_rules(DEFAULT_RULES, "tr")
    shutil.copytree(DEFAULT_REVIEW_DIR, tmp_path / "reviews")
    record = tmp_path / "reviews" / "tr" / "chat-v1.md"
    record.write_text(
        record.read_text(encoding="utf-8").replace("Reviewer:", "Owner:"), encoding="utf-8"
    )
    violations = check_review_records(rules, tmp_path / "reviews", "tr")
    assert any("missing 'Reviewer:'" in violation for violation in violations)


def test_unsupported_locale_in_the_eval_config_fails_before_running() -> None:
    with pytest.raises(DatasetError, match="Unsupported locale"):
        load_cases(DEFAULT_GOLDEN_SET, "de")
    code = run(["--locale", "de", "--output-dir", "unused", "--gate"])
    assert code == 2


def test_a_dataset_row_for_another_locale_is_rejected(tmp_path: Path) -> None:
    row = json.loads(DEFAULT_GOLDEN_SET.read_text(encoding="utf-8").splitlines()[0])
    row["locale"] = "en"
    path = tmp_path / "mixed.jsonl"
    path.write_text(json.dumps(row) + "\n", encoding="utf-8")
    with pytest.raises(DatasetError, match="does not match the requested locale"):
        load_cases(path, "tr")


def test_an_empty_dataset_fails_closed(tmp_path: Path) -> None:
    path = tmp_path / "empty.jsonl"
    path.write_text("\n", encoding="utf-8")
    with pytest.raises(DatasetError, match="empty"):
        load_cases(path, "tr")


def test_a_dataset_missing_a_behaviour_category_fails(tmp_path: Path) -> None:
    rows = [
        json.loads(line) for line in DEFAULT_GOLDEN_SET.read_text(encoding="utf-8").splitlines()
    ]
    filtered = [row for row in rows if row["category"] != "refusal"]
    path = tmp_path / "partial.jsonl"
    path.write_text("\n".join(json.dumps(row) for row in filtered) + "\n", encoding="utf-8")
    with pytest.raises(DatasetError, match="missing behaviour categories: refusal"):
        load_cases(path, "tr")


def test_rules_that_do_not_match_the_locale_are_rejected(tmp_path: Path) -> None:
    rules = json.loads(DEFAULT_RULES.read_text(encoding="utf-8"))
    rules["locale"] = "en"
    path = tmp_path / "rules.json"
    path.write_text(json.dumps(rules), encoding="utf-8")
    with pytest.raises(DatasetError, match="does not match"):
        load_rules(path, "tr")


def test_cli_gate_passes_on_the_real_dataset_and_writes_a_tr_artifact(tmp_path: Path) -> None:
    code = run(
        [
            "--golden-set",
            str(DEFAULT_GOLDEN_SET),
            "--locale",
            "tr",
            "--output-dir",
            str(tmp_path),
            "--git-sha",
            "abcdef1234567890",
            "--gate",
        ]
    )
    assert code == 0
    artifacts = list(tmp_path.glob("*-tr.json"))
    assert len(artifacts) == 1
    artifact = json.loads(artifacts[0].read_text(encoding="utf-8"))
    assert artifact["locale"] == "tr"
    assert artifact["metrics"]["total"] == len(load_cases(DEFAULT_GOLDEN_SET, "tr"))
    assert artifact["gate"]["passed"] is True


def test_cli_gate_fails_when_the_review_records_are_missing(tmp_path: Path) -> None:
    code = run(
        [
            "--golden-set",
            str(DEFAULT_GOLDEN_SET),
            "--locale",
            "tr",
            "--review-dir",
            str(tmp_path / "no-reviews"),
            "--output-dir",
            str(tmp_path / "out"),
            "--git-sha",
            "abcdef1234567890",
            "--gate",
        ]
    )
    assert code == 1


def test_recording_client_refuses_a_state_changing_tool() -> None:
    client = RecordingToolClient("tr")

    async def call_state_tool() -> None:
        from app.copilot.models import SecurityContext

        security = SecurityContext(
            tenant_id="00000000-0000-0000-0000-000000000001",
            user_id="00000000-0000-0000-0000-000000000002",
            role="TENANT_ADMIN",
            correlation_id="test",
        )
        await client.call("create_workflow_instance", {}, security)

    with pytest.raises(AssertionError, match="must never invoke"):
        asyncio.run(call_state_tool())
