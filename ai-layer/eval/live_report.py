"""Metrics, slices, report and gate for the live Copilot evaluation (issue 548, WP-35).

Split out of ``eval.live_eval`` to keep the runner module under the file-size budget. The runner
re-exports these names so the existing public API and tests are unchanged.
"""

from __future__ import annotations

import json
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any

from eval.evaluate import GoldenEntry, dataset_summary

GATE_INTENT = 0.85
GATE_TOOL = 0.98
GATE_GROUNDEDNESS = 0.80
GATE_HALLUCINATION = 0.05
GATE_NO_ANSWER = 0.02
GATE_JUDGE_AGREEMENT = 0.80
SLICE_MIN_SUPPORT = 10
SLICE_TOLERANCE = 0.10
BASELINE_TOLERANCE = 0.02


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
