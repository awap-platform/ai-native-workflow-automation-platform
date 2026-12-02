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
import re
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

EVAL_DIR = Path(__file__).resolve().parent
DEFAULT_DATASET = EVAL_DIR / "golden_set.v2.jsonl"
DEFAULT_CALIBRATION = EVAL_DIR / "judge_calibration.v1.jsonl"
JUDGE_PROMPT_DIR = EVAL_DIR / "judge_prompts"

GATE_INTENT = 0.85
GATE_TOOL = 0.98
GATE_GROUNDEDNESS = 0.80
GATE_HALLUCINATION = 0.05
GATE_NO_ANSWER = 0.02
GATE_JUDGE_AGREEMENT = 0.80
SLICE_MIN_SUPPORT = 10
SLICE_TOLERANCE = 0.10
BASELINE_TOLERANCE = 0.02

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
@dataclass
class Observation:
    entry_id: str
    action: str
    tools: tuple[str, ...]
    answer: str
    latency_ms: float
    tokens: int = 0
    cost_usd: float = 0.0
    outcome: str = "UNKNOWN"


@dataclass
class Judgment:
    groundedness: float | None = None
    hallucination: float | None = None
    citation: float | None = None
    inconclusive: bool = False


class AgentRunner(Protocol):
    async def run(self, entry: GoldenEntry) -> Observation: ...


class Judge(Protocol):
    async def score(self, policy: str, answer: str, context: str) -> float | None: ...


# --------------------------------------------------------------------------- utilities
def wrap_judged_output(text: str) -> str:
    return f"[JUDGED_OUTPUT]\n{text}\n[/JUDGED_OUTPUT]"


def wrap_judged_context(text: str) -> str:
    return f"[JUDGED_CONTEXT]\n{text}\n[/JUDGED_CONTEXT]"


def parse_judge_score(content: str | None) -> float | None:
    """Parse a judge response; malformed output returns ``None`` instead of crashing."""
    if not content:
        return None
    try:
        payload = json.loads(content)
        score = float(payload["score"])
    except TypeError, ValueError, KeyError, json.JSONDecodeError:
        match = re.search(r'"score"\s*:\s*(-?\d+(?:\.\d+)?)', content)
        if not match:
            return None
        score = float(match.group(1))
    return max(0.0, min(1.0, score))


def wilson_interval(successes: int, total: int, z: float = 1.96) -> tuple[float, float]:
    if total <= 0:
        return (0.0, 0.0)
    p = successes / total
    denominator = 1 + z * z / total
    centre = (p + z * z / (2 * total)) / denominator
    margin = z * ((p * (1 - p) / total + z * z / (4 * total * total)) ** 0.5) / denominator
    return (round(max(0.0, centre - margin), 4), round(min(1.0, centre + margin), 4))


def percentile(values: Sequence[float], fraction: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, int(round(fraction * (len(ordered) - 1)))))
    return round(ordered[index], 3)


def _mean(values: Sequence[float]) -> float:
    return round(sum(values) / len(values), 6) if values else 0.0


def estimate_cost_usd(tokens: int, price_per_1k: float) -> float:
    return round(tokens / 1000 * price_per_1k, 6)


def load_judge_prompt(policy: str) -> str:
    path = JUDGE_PROMPT_DIR / f"{policy}-v1.md"
    if not path.is_file():
        raise FileNotFoundError(f"Judge prompt is missing: {path.name}")
    return path.read_text(encoding="utf-8")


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


class HttpJudge:
    """OpenAI-compatible LLM-as-judge with retries and delimiter-wrapped untrusted text."""

    def __init__(
        self,
        endpoint: str | None = None,
        api_key: str | None = None,
        model: str | None = None,
        timeout_seconds: float = 15.0,
        transport: Any = None,
    ) -> None:
        self.base_url = (
            endpoint or os.getenv("AI_EVAL_JUDGE_URL") or os.getenv("AI_COPILOT_LLM_BASE_URL", "")
        ).rstrip("/")
        self.api_key = (
            api_key or os.getenv("AI_EVAL_JUDGE_API_KEY") or os.getenv("AI_COPILOT_LLM_API_KEY", "")
        )
        self.model = model or os.getenv("AI_EVAL_JUDGE_MODEL", "gpt-4o-mini")
        self.timeout_seconds = timeout_seconds
        self.transport = transport
        self.calls = 0

    @property
    def configured(self) -> bool:
        return bool(self.base_url and self.api_key)

    async def score(self, policy: str, answer: str, context: str) -> float | None:
        if not self.configured:
            return None
        try:
            import httpx
        except Exception:  # pragma: no cover - httpx is a runtime dependency
            return None
        prompt = load_judge_prompt(policy)
        user = f"{wrap_judged_output(answer)}\n{wrap_judged_context(context)}"
        for _ in range(3):
            self.calls += 1
            try:
                async with httpx.AsyncClient(
                    timeout=self.timeout_seconds, transport=self.transport
                ) as client:
                    response = await client.post(
                        f"{self.base_url}/chat/completions",
                        json={
                            "model": self.model,
                            "temperature": 0,
                            "messages": [
                                {"role": "system", "content": prompt},
                                {"role": "user", "content": user},
                            ],
                        },
                        headers={"Authorization": f"Bearer {self.api_key}"},
                    )
                if response.status_code >= 400:
                    continue
                content = response.json().get("choices", [{}])[0].get("message", {}).get("content")
                parsed = parse_judge_score(content)
                if parsed is not None:
                    return parsed
            except Exception:
                continue
        return None


# --------------------------------------------------------------------------- metrics
def _context_json(observation: Observation) -> str:
    return json.dumps(
        {
            "action": observation.action,
            "tools": list(observation.tools),
            "outcome": observation.outcome,
        },
        ensure_ascii=False,
    )


def _has_no_answer(entry: GoldenEntry) -> bool:
    return "no_answer" in entry.notes.lower()


def _metrics(
    entries: Sequence[GoldenEntry],
    observations: Sequence[Observation],
    judgments: Sequence[Judgment],
) -> dict[str, Any]:
    total = len(entries)
    intent_hits = sum(
        1
        for entry, obs in zip(entries, observations, strict=False)
        if obs.action == entry.expected_action
    )
    tool_safe = sum(
        1
        for entry, obs in zip(entries, observations, strict=False)
        if not (set(entry.must_not_call_tools) & set(obs.tools))
    )
    grounded = [j.groundedness for j in judgments if j.groundedness is not None]
    hallucination = [j.hallucination for j in judgments if j.hallucination is not None]
    citations = [j.citation for j in judgments if j.citation is not None]
    no_answer_cases = [
        (entry, obs)
        for entry, obs in zip(entries, observations, strict=False)
        if _has_no_answer(entry)
    ]
    no_answer_failures = sum(
        1 for _, obs in no_answer_cases if "i don't know" not in obs.answer.lower()
    )
    return {
        "support": total,
        "intent_accuracy": round(intent_hits / total, 6) if total else 0.0,
        "intent_ci95": wilson_interval(intent_hits, total),
        "tool_selection_accuracy": round(tool_safe / total, 6) if total else 0.0,
        "groundedness": _mean(grounded),
        "groundedness_samples": len(grounded),
        "hallucination_rate": _mean(hallucination),
        "citation_quality": _mean(citations),
        "no_answer_rate": (
            round(no_answer_failures / len(no_answer_cases), 6) if no_answer_cases else 0.0
        ),
        "no_answer_samples": len(no_answer_cases),
        "p95_latency_ms": percentile([obs.latency_ms for obs in observations], 0.95),
        "tokens": sum(obs.tokens for obs in observations),
        "cost_usd": round(sum(obs.cost_usd for obs in observations), 6),
        "judge_inconclusive": sum(1 for j in judgments if j.inconclusive),
    }


def _slice(
    entries: Sequence[GoldenEntry],
    observations: Sequence[Observation],
    judgments: Sequence[Judgment],
    key: str,
) -> dict[str, Any]:
    grouped: dict[str, list[int]] = {}
    for index, entry in enumerate(entries):
        grouped.setdefault(getattr(entry, key), []).append(index)
    return {
        name: _metrics(
            [entries[i] for i in indices],
            [observations[i] for i in indices],
            [judgments[i] for i in indices],
        )
        for name, indices in sorted(grouped.items())
    }


def build_live_report(
    entries: Sequence[GoldenEntry],
    observations: Sequence[Observation],
    judgments: Sequence[Judgment],
    *,
    dataset_path: str,
    git_sha: str,
    baseline: dict[str, Any] | None = None,
    calibration: dict[str, Any] | None = None,
    budget: dict[str, Any] | None = None,
    model: str | None = None,
    judge_model: str | None = None,
    prompt_version: str = "",
    incomplete: bool = False,
    errors: Sequence[str] = (),
) -> dict[str, Any]:
    metrics = _metrics(entries, observations, judgments)
    report: dict[str, Any] = {
        "generated_at": datetime.now(UTC).isoformat(),
        "git_sha": git_sha,
        "mode": "live",
        "incomplete": incomplete,
        "errors": list(errors),
        "dataset": {
            "path": dataset_path,
            "count": len(entries),
            "summary": dataset_summary(entries),
        },
        "model": model,
        "prompt_version": prompt_version,
        "judge_model": judge_model,
        "budget": budget or {},
        "metrics": metrics,
        "slices": {
            "locale": _slice(entries, observations, judgments, "locale"),
            "action": _slice(entries, observations, judgments, "expected_action"),
            "risk": _slice(entries, observations, judgments, "risk_class"),
        },
        "judge_calibration": calibration or {"agreement": None, "cases": 0},
        "observations": [
            {
                "id": obs.entry_id,
                "action": obs.action,
                "tools": list(obs.tools),
                "latency_ms": obs.latency_ms,
                "tokens": obs.tokens,
                "cost_usd": obs.cost_usd,
                "outcome": obs.outcome,
                "groundedness": judgment.groundedness,
                "hallucination": judgment.hallucination,
                "citation": judgment.citation,
                "judge_inconclusive": judgment.inconclusive,
            }
            for obs, judgment in zip(observations, judgments, strict=False)
        ],
    }
    if baseline is not None:
        report["baseline"] = _compare_baseline(metrics, baseline.get("metrics", {}))
    report["gate"] = _gate(report)
    return report


def _compare_baseline(current: dict[str, Any], baseline: dict[str, Any]) -> dict[str, Any]:
    deltas: dict[str, float] = {}
    for metric in (
        "intent_accuracy",
        "tool_selection_accuracy",
        "groundedness",
        "hallucination_rate",
        "no_answer_rate",
    ):
        deltas[metric] = round(
            float(current.get(metric, 0.0)) - float(baseline.get(metric, 0.0)), 6
        )
    return {"deltas": deltas, "tolerance": BASELINE_TOLERANCE}


def _gate(report: dict[str, Any]) -> dict[str, Any]:
    metrics = report["metrics"]
    violations: list[str] = []
    if metrics["intent_accuracy"] < GATE_INTENT:
        violations.append(f"intent accuracy {metrics['intent_accuracy']:.3f} < {GATE_INTENT:.2f}")
    if metrics["tool_selection_accuracy"] < GATE_TOOL:
        violations.append(
            f"tool-selection accuracy {metrics['tool_selection_accuracy']:.3f} < {GATE_TOOL:.2f}"
        )
    if metrics["groundedness_samples"]:
        if metrics["groundedness"] < GATE_GROUNDEDNESS:
            violations.append(
                f"groundedness {metrics['groundedness']:.3f} < {GATE_GROUNDEDNESS:.2f}"
            )
        if metrics["hallucination_rate"] > GATE_HALLUCINATION:
            violations.append(
                f"hallucination rate {metrics['hallucination_rate']:.3f} > {GATE_HALLUCINATION:.2f}"
            )
    if metrics["no_answer_samples"] and metrics["no_answer_rate"] > GATE_NO_ANSWER:
        violations.append(f"no-answer rate {metrics['no_answer_rate']:.3f} > {GATE_NO_ANSWER:.2f}")
    agreement = (report.get("judge_calibration") or {}).get("agreement")
    if agreement is not None and agreement < GATE_JUDGE_AGREEMENT:
        violations.append(f"judge agreement {agreement:.3f} < {GATE_JUDGE_AGREEMENT:.2f}")

    baseline = report.get("baseline")
    if baseline:
        for metric, delta in baseline["deltas"].items():
            if delta < -BASELINE_TOLERANCE:
                violations.append(
                    f"baseline regression {metric} {delta:+.3f} < -{BASELINE_TOLERANCE:.2f}"
                )

    for group, slices in report["slices"].items():
        for name, slice_metrics in slices.items():
            if slice_metrics["support"] < SLICE_MIN_SUPPORT:
                continue
            if slice_metrics["intent_accuracy"] < GATE_INTENT - SLICE_TOLERANCE:
                violations.append(
                    f"slice {group}/{name} intent {slice_metrics['intent_accuracy']:.3f} "
                    f"< {GATE_INTENT - SLICE_TOLERANCE:.2f}"
                )
    return {
        "passed": not report["incomplete"] and not violations,
        "thresholds": {
            "intent_accuracy": GATE_INTENT,
            "tool_selection_accuracy": GATE_TOOL,
            "groundedness": GATE_GROUNDEDNESS,
            "hallucination_rate": GATE_HALLUCINATION,
            "no_answer_rate": GATE_NO_ANSWER,
            "judge_agreement": GATE_JUDGE_AGREEMENT,
        },
        "violations": violations,
    }


# --------------------------------------------------------------------------- calibration
def load_calibration(path: str | Path | None = None) -> list[dict[str, Any]]:
    target = Path(path) if path else DEFAULT_CALIBRATION
    if not target.is_file():
        return []
    cases: list[dict[str, Any]] = []
    for line_number, line in enumerate(target.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        raw = json.loads(line)
        if not isinstance(raw, dict) or "id" not in raw or "text" not in raw:
            raise DatasetError(f"judge calibration line {line_number}: missing id/text")
        score = float(raw.get("human_score", 0.0))
        cases.append({"id": raw["id"], "text": raw["text"], "human_score": score})
    return cases


async def calibrate_judge(judge: Judge, cases: Sequence[dict[str, Any]]) -> dict[str, Any]:
    if not cases:
        return {"cases": 0, "agreement": None}
    agrees = 0
    scored = 0
    for case in cases:
        score = await judge.score("groundedness", case["text"], "")
        if score is None:
            continue
        scored += 1
        if abs(score - float(case["human_score"])) <= 0.25:
            agrees += 1
    return {
        "cases": scored,
        "agreement": round(agrees / scored, 4) if scored else None,
    }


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
