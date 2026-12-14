"""LLM-as-judge machinery for the live Copilot evaluation (issue 548, WP-35).

Split out of ``eval.live_eval`` so the live evaluation runner stays under the file-size budget
while the judge prompt wrapping, HTTP client, calibration loading and parser keep their own
module. ``eval.live_eval`` re-exports every name here to preserve the existing public API.
"""

from __future__ import annotations

import json
import os
import re
from collections.abc import Sequence
from pathlib import Path
from typing import Any, Protocol

from eval.evaluate import DatasetError

EVAL_DIR = Path(__file__).resolve().parent
DEFAULT_CALIBRATION = EVAL_DIR / "judge_calibration.v1.jsonl"
JUDGE_PROMPT_DIR = EVAL_DIR / "judge_prompts"


class Judge(Protocol):
    async def score(self, policy: str, answer: str, context: str) -> float | None: ...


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


def load_judge_prompt(policy: str) -> str:
    path = JUDGE_PROMPT_DIR / f"{policy}-v1.md"
    if not path.is_file():
        raise FileNotFoundError(f"Judge prompt is missing: {path.name}")
    return path.read_text(encoding="utf-8")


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
