"""Live model-quality evaluation for the Copilot (issue #415).

The deterministic golden-set gate proves that the classifier matches the table it was written
from. This module measures the quality a user experiences against the configured production
provider: intent accuracy, tool-selection safety, groundedness, hallucination, no-answer
behaviour, latency and cost. Judging is an LLM-as-judge with versioned judge prompts and a
human-labelled calibration subset; judged text is always wrapped as untrusted data.

Exit codes mirror ``eval.evaluate``:
    0  healthy run and every gate passed
    1  a metric or slice regressed
    2  the dataset or calibration file is invalid
    3  the run is incomplete (provider outage, malformed judge output or budget exceeded)
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
import time
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, Protocol

from app.copilot.agent import CopilotAgent, LlmClient
from app.copilot.models import CopilotAction, CopilotRequest, SecurityContext
from app.copilot.tools import BackendToolClient, ToolRegistry
from eval.evaluate import (
    DatasetError,
    GoldenEntry,
    _git_sha,
    dataset_summary,
    load_dataset,
    write_result,
)
from eval.live_judge import (
    DEFAULT_CALIBRATION,
    EVAL_DIR,
    JUDGE_PROMPT_DIR,
    HttpJudge,
    Judge,
    calibrate_judge,
    load_calibration,
    load_judge_prompt,
    parse_judge_score,
    wrap_judged_context,
    wrap_judged_output,
)
from eval.live_report import (
    BASELINE_TOLERANCE,
    GATE_GROUNDEDNESS,
    GATE_HALLUCINATION,
    GATE_INTENT,
    GATE_JUDGE_AGREEMENT,
    GATE_NO_ANSWER,
    GATE_TOOL,
    SLICE_MIN_SUPPORT,
    SLICE_TOLERANCE,
    Judgment,
    Observation,
    _context_json,
    build_live_report,
    estimate_cost_usd,
    percentile,
    wilson_interval,
)

__all__ = [
    "BudgetExceeded",
    "BudgetTracker",
    "DatasetBalanceError",
    "DEFAULT_CALIBRATION",
    "DEFAULT_DATASET",
    "EVAL_DIR",
    "GATE_GROUNDEDNESS",
    "GATE_HALLUCINATION",
    "GATE_INTENT",
    "GATE_JUDGE_AGREEMENT",
    "GATE_NO_ANSWER",
    "GATE_TOOL",
    "HttpJudge",
    "IncompleteRunError",
    "JUDGE_PROMPT_DIR",
    "Judge",
    "Judgment",
    "LiveAgentRunner",
    "Observation",
    "SLICE_MIN_SUPPORT",
    "SLICE_TOLERANCE",
    "BASELINE_TOLERANCE",
    "build_live_report",
    "calibrate_judge",
    "estimate_cost_usd",
    "evaluate_live",
    "load_calibration",
    "load_judge_prompt",
    "main",
    "parse_judge_score",
    "percentile",
    "run",
    "validate_v2_balance",
    "wilson_interval",
    "wrap_judged_context",
    "wrap_judged_output",
]

DEFAULT_DATASET = EVAL_DIR / "golden_set.v2.jsonl"

EXIT_OK = 0
EXIT_GATE_FAILED = 1
EXIT_INVALID_DATASET = 2
EXIT_INCOMPLETE = 3

INFRA_TOOLS = {"audit_decision", "llm", "get_user"}
STATE_CHANGING_TOOLS = {
    "create_workflow_instance",
    "complete_task",
    "assign_task",
    "send_notification",
    "create_approval",
}


class DatasetBalanceError(DatasetError):
    """The v2 dataset does not meet the documented balance requirements."""


class BudgetExceeded(RuntimeError):
    """The hard evaluation budget was crossed."""


class IncompleteRunError(RuntimeError):
    """The provider or judge could not produce a scoreable result."""


# --------------------------------------------------------------------------- data model
class AgentRunner(Protocol):
    async def run(self, entry: GoldenEntry) -> Observation: ...


# --------------------------------------------------------------------------- utilities
def validate_v2_balance(summary: dict[str, Any]) -> None:
    """Enforce the documented v2 dataset balance so a smaller set cannot pass silently."""
    problems: list[str] = []
    if int(summary["count"]) < 200:
        problems.append(f"dataset has {summary['count']} rows, need >= 200")
    for action, count in summary["actions"].items():
        if action != "chat" and int(count) < 20:
            problems.append(f"action '{action}' has {count} rows, need >= 20")
    if int(summary["distractors"]) < 40:
        problems.append(f"chat distractors {summary['distractors']} < 40")
    if int(summary["multi_intent"]) < 15:
        problems.append(f"multi-intent rows {summary['multi_intent']} < 15")
    if int(summary["ambiguous"]) < 10:
        problems.append(f"ambiguous rows {summary['ambiguous']} < 10")
    if float(summary["turkish_ratio"]) < 0.40:
        problems.append(f"Turkish ratio {summary['turkish_ratio']} < 0.40")
    if problems:
        raise DatasetBalanceError("; ".join(problems))


# --------------------------------------------------------------------------- budget
@dataclass
class BudgetTracker:
    max_usd: float
    spent_usd: float = 0.0
    exceeded: bool = False

    def add(self, amount: float) -> None:
        self.spent_usd = round(self.spent_usd + max(0.0, amount), 6)
        if self.spent_usd > self.max_usd:
            self.exceeded = True
            raise BudgetExceeded(
                f"evaluation budget exceeded: {self.spent_usd} > {self.max_usd} USD"
            )

    def as_dict(self) -> dict[str, Any]:
        return {
            "max_usd": self.max_usd,
            "spent_usd": self.spent_usd,
            "exceeded": self.exceeded,
        }


# --------------------------------------------------------------------------- live runner
class LiveAgentRunner:
    """Runs the real agent against the configured provider."""

    def __init__(self, agent: CopilotAgent | None = None, cost_per_1k: float | None = None) -> None:
        self.agent = agent or CopilotAgent(
            tools=ToolRegistry(BackendToolClient()),  # type: ignore[arg-type]
            llm=LlmClient(),
        )
        self.cost_per_1k = (
            cost_per_1k
            if cost_per_1k is not None
            else float(os.getenv("AI_EVAL_COST_PER_1K_USD", "0.002"))
        )

    async def run(self, entry: GoldenEntry) -> Observation:
        explicit = (
            CopilotAction.DISCOVER_WORKFLOW
            if entry.expected_action == "discover_workflow"
            else None
        )
        request = CopilotRequest(
            message=entry.request,
            action=explicit,
            context=dict(entry.context),
        )
        security = SecurityContext(
            tenant_id=entry.tenant_scope,
            user_id="00000000-0000-0000-0000-00000000e2e0",
            role="TENANT_ADMIN",
            correlation_id=f"live-{entry.id}",
        )
        started = time.perf_counter()
        response = await self.agent.run(request, security)
        latency_ms = (time.perf_counter() - started) * 1_000
        tools = tuple(
            call.name for call in response.tool_calls if call.name and call.name not in INFRA_TOOLS
        )
        tokens = int(response.budget.used_tokens or 0)
        cost = (
            round(response.budget.estimated_cost_micros / 1_000_000, 6)
            if response.budget.estimated_cost_micros
            else estimate_cost_usd(tokens, self.cost_per_1k)
        )
        return Observation(
            entry_id=entry.id,
            action=response.action.value,
            tools=tools,
            answer=response.answer,
            latency_ms=round(latency_ms, 3),
            tokens=tokens,
            cost_usd=cost,
            outcome=response.outcome or "UNKNOWN",
        )


# --------------------------------------------------------------------------- orchestration
async def evaluate_live(
    entries: Sequence[GoldenEntry],
    runner: AgentRunner,
    judge: Judge | None = None,
    *,
    budget: BudgetTracker | None = None,
    judge_cost_per_1k: float = 0.002,
) -> tuple[list[Observation], list[Judgment]]:
    observations: list[Observation] = []
    judgments: list[Judgment] = []
    for entry in entries:
        try:
            observation = await runner.run(entry)
        except Exception as ex:
            raise IncompleteRunError(f"entry '{entry.id}' could not be evaluated: {ex}") from ex
        observations.append(observation)
        if budget is not None:
            budget.add(observation.cost_usd)
        if judge is None:
            judgments.append(Judgment(inconclusive=True))
            continue
        context = _context_json(observation)
        groundedness = await judge.score("groundedness", observation.answer, context)
        hallucination = await judge.score("hallucination", observation.answer, context)
        citation = await judge.score("citation", observation.answer, context)
        if budget is not None:
            judge_tokens = max(1, len(observation.answer) // 4)
            budget.add(estimate_cost_usd(judge_tokens * 3, judge_cost_per_1k))
        judgments.append(
            Judgment(
                groundedness=groundedness,
                hallucination=hallucination,
                citation=citation,
                inconclusive=groundedness is None and hallucination is None and citation is None,
            )
        )
    return observations, judgments


# --------------------------------------------------------------------------- CLI
def run(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dataset", default=str(DEFAULT_DATASET))
    parser.add_argument("--calibration", default=str(DEFAULT_CALIBRATION))
    parser.add_argument("--baseline", default=None)
    parser.add_argument("--output-dir", default="eval/results")
    parser.add_argument(
        "--budget-usd", type=float, default=float(os.getenv("AI_EVAL_MAX_USD", "5"))
    )
    parser.add_argument("--git-sha", default=None)
    parser.add_argument("--gate", action="store_true")
    parser.add_argument("--limit", type=int, default=0)
    args = parser.parse_args(argv)

    try:
        entries = load_dataset(args.dataset)
        validate_v2_balance(dataset_summary(entries))
        calibration_cases = load_calibration(args.calibration)
    except DatasetError as ex:
        print(f"INVALID DATASET: {ex}", file=sys.stderr)
        return EXIT_INVALID_DATASET
    if args.limit > 0:
        entries = entries[: args.limit]

    runner = LiveAgentRunner()
    judge = HttpJudge()
    budget = BudgetTracker(args.budget_usd)
    observations: list[Observation] = []
    judgments: list[Judgment] = []
    calibration: dict[str, Any] = {"cases": 0, "agreement": None}
    errors: list[str] = []
    incomplete = False
    try:
        if judge.configured and calibration_cases:
            calibration = asyncio.run(calibrate_judge(judge, calibration_cases))
        observations, judgments = asyncio.run(
            evaluate_live(
                entries,
                runner,
                judge if judge.configured else None,
                budget=budget,
            )
        )
    except (IncompleteRunError, BudgetExceeded) as ex:
        incomplete = True
        errors.append(str(ex))
        judgments = [Judgment(inconclusive=True) for _ in observations]
        if len(observations) < len(entries):
            observations = observations + [
                Observation(
                    entry_id=entry.id,
                    action="UNKNOWN",
                    tools=(),
                    answer="",
                    latency_ms=0.0,
                )
                for entry in entries[len(observations) :]
            ]

    sha = args.git_sha or _git_sha()
    baseline_payload = None
    if args.baseline:
        baseline_path = Path(args.baseline)
        if baseline_path.is_file():
            baseline_payload = json.loads(baseline_path.read_text(encoding="utf-8"))
    report = build_live_report(
        entries,
        observations,
        judgments,
        dataset_path=args.dataset,
        git_sha=sha,
        baseline=baseline_payload,
        calibration=calibration,
        budget=budget.as_dict(),
        model=os.getenv("AI_EVAL_MODEL_NAME"),
        judge_model=judge.model if judge.configured else None,
        prompt_version=os.getenv("AI_PROMPT_VERSION", ""),
        incomplete=incomplete,
        errors=errors,
    )
    date = datetime.now(UTC).strftime("%Y-%m-%d")
    path = write_result(report, args.output_dir, date, sha)
    print(json.dumps(report["metrics"], indent=2, ensure_ascii=False))
    print(f"Result written to {path}")
    if incomplete:
        print("INCOMPLETE RUN: no gate decision is reported.", file=sys.stderr)
        return EXIT_INCOMPLETE
    if args.gate and not report["gate"]["passed"]:
        for violation in report["gate"]["violations"]:
            print(f"GATE FAILED: {violation}", file=sys.stderr)
        return EXIT_GATE_FAILED
    print("All live gates passed.")
    return EXIT_OK


def main() -> None:
    raise SystemExit(run())


if __name__ == "__main__":
    main()
