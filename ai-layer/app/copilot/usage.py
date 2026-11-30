"""The LLM usage row shared by the gateway, the in-memory ledger and the Redis ledger."""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import UTC, datetime


@dataclass(frozen=True)
class LlmUsage:
    tenant_id: str
    request_key: str
    prompt_hash: str
    model: str
    prompt_tokens: int
    completion_tokens: int
    cost_micros: int
    cached: bool
    fallback_reason: str | None
    occurred_at: datetime = field(default_factory=lambda: datetime.now(UTC))
