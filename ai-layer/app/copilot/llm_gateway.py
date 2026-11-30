"""Shared AI-layer LLM gateway (issue #294).

Every Copilot model call goes through this gateway. It enforces a tenant-scoped monthly token
budget, a per-tenant per-minute rate limit, a tenant/prompt/model-scoped response cache and an
optional fallback provider. Usage is recorded idempotently by
``(tenant, request_key, prompt_hash, model)``.

The default store and budget state are in-memory, so a multi-replica deployment must move them to a
shared store; the `UsageStore` protocol is the seam for that migration. A failed usage write is
fail-closed: the caller receives `LlmUnavailable` rather than an unaudited answer.
"""

from __future__ import annotations

import hashlib
import json
import math
import threading
import time
from collections import OrderedDict, deque
from collections.abc import Callable
from dataclasses import dataclass, field, replace
from datetime import UTC, datetime
from typing import Protocol

from app.copilot.metrics import CopilotMetrics
from app.copilot.shared_state import SharedState, StateStoreUnavailable
from app.copilot.usage import LlmUsage


class LlmError(RuntimeError):
    """Base class for typed, user-facing LLM errors."""

    def __init__(self, message: str, retry_after_seconds: int = 0) -> None:
        super().__init__(message)
        self.retry_after_seconds = max(0, retry_after_seconds)


class LlmBudgetExceeded(LlmError):
    """The tenant's monthly token budget would be exceeded before the provider call."""


class LlmRateLimited(LlmError):
    """The tenant exceeded its per-minute request allowance."""


class LlmUnavailable(LlmError):
    """Every configured provider failed; no answer is fabricated."""


class LlmClientProtocol(Protocol):
    async def complete(self, prompt: str, user_message: str, model: str) -> str | None: ...


@dataclass(frozen=True)
class LlmResult:
    text: str | None
    provider: str
    model: str
    cached: bool
    fallback_reason: str | None
    usage: LlmUsage


class UsageStore(Protocol):
    def record(self, usage: LlmUsage) -> bool:
        """Return False when the exact usage row already exists (idempotent write)."""

    def total_tokens(self, tenant_id: str) -> int: ...

    def rows(self, tenant_id: str) -> list[LlmUsage]: ...

    def reconcile(self, tenant_id: str) -> dict[str, int]: ...


class InMemoryUsageStore:
    """Thread-safe ledger used for tests and single-process deployments."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._rows: dict[tuple[str, str, str, str], LlmUsage] = {}

    def record(self, usage: LlmUsage) -> bool:
        key = (usage.tenant_id, usage.request_key, usage.prompt_hash, usage.model)
        with self._lock:
            if key in self._rows:
                return False
            self._rows[key] = usage
            return True

    def total_tokens(self, tenant_id: str) -> int:
        with self._lock:
            return sum(
                row.prompt_tokens + row.completion_tokens
                for row in self._rows.values()
                if row.tenant_id == tenant_id
            )

    def rows(self, tenant_id: str) -> list[LlmUsage]:
        with self._lock:
            return [row for row in self._rows.values() if row.tenant_id == tenant_id]

    def reconcile(self, tenant_id: str) -> dict[str, int]:
        with self._lock:
            rows = [row for row in self._rows.values() if row.tenant_id == tenant_id]
        return {
            "rows": len(rows),
            "tokens": sum(row.prompt_tokens + row.completion_tokens for row in rows),
            "cost_micros": sum(row.cost_micros for row in rows),
        }


class TenantLlmCache:
    """Tenant-safe LRU + TTL cache keyed by tenant, prompt hash, model and message."""

    def __init__(self, ttl_seconds: float = 30.0, max_entries: int = 256) -> None:
        self.ttl_seconds = max(0.0, ttl_seconds)
        self.max_entries = max(1, max_entries)
        self._lock = threading.Lock()
        self._entries: OrderedDict[str, tuple[str, float]] = OrderedDict()

    def get(self, key: str) -> str | None:
        with self._lock:
            entry = self._entries.get(key)
            if entry is None:
                return None
            text, expires_at = entry
            if expires_at <= time.time():
                self._entries.pop(key, None)
                return None
            self._entries.move_to_end(key)
            return text

    def put(self, key: str, text: str) -> None:
        if self.ttl_seconds <= 0:
            return
        with self._lock:
            self._entries[key] = (text, time.time() + self.ttl_seconds)
            self._entries.move_to_end(key)
            while len(self._entries) > self.max_entries:
                self._entries.popitem(last=False)

    def __len__(self) -> int:
        with self._lock:
            return len(self._entries)


@dataclass
class _TenantState:
    month: str
    used_tokens: int = 0
    calls: deque[float] = field(default_factory=deque)


def estimate_tokens(text: str) -> int:
    """Conservative character-based estimate used for admission and usage rows."""
    if not text:
        return 0
    return max(1, math.ceil(len(text) / 4))


def _provider_id(client: object, default: str) -> str:
    return str(getattr(client, "provider_id", default))


class LlmGateway:
    def __init__(
        self,
        primary: LlmClientProtocol,
        *,
        fallback: LlmClientProtocol | None = None,
        metrics: CopilotMetrics | None = None,
        monthly_budget_tokens: int = 1_000_000,
        per_minute_limit: int = 60,
        cache_ttl_seconds: float = 30.0,
        cache_max_entries: int = 256,
        cost_micros_per_token: int = 2,
        max_output_tokens: int = 1_024,
        store: UsageStore | None = None,
        clock: Callable[[], datetime] | None = None,
        shared: SharedState | None = None,
    ) -> None:
        self.primary = primary
        self.fallback = fallback
        self.metrics = metrics or CopilotMetrics()
        self.monthly_budget_tokens = monthly_budget_tokens if monthly_budget_tokens > 0 else None
        self.per_minute_limit = per_minute_limit if per_minute_limit > 0 else None
        self.cost_micros_per_token = max(0, cost_micros_per_token)
        self.max_output_tokens = max(1, max_output_tokens)
        self.shared = shared
        self._budget = shared.budget if shared is not None else None
        self._rate = shared.rate if shared is not None else None
        if shared is not None and shared.cache is not None:
            self.cache = shared.cache
        else:
            self.cache = (
                TenantLlmCache(cache_ttl_seconds, cache_max_entries)
                if cache_ttl_seconds > 0
                else None
            )
        if store is not None:
            self.store = store
        elif shared is not None and shared.usage is not None:
            self.store = shared.usage
        else:
            self.store = InMemoryUsageStore()
        self._clock = clock or (lambda: datetime.now(UTC))
        self._lock = threading.Lock()
        self._states: dict[str, _TenantState] = {}
        self._completed: dict[tuple[str, str, str, str], LlmResult] = {}

    async def complete(
        self,
        prompt: str,
        user_message: str,
        model: str,
        *,
        tenant_id: str,
        prompt_hash: str = "",
        request_key: str | None = None,
    ) -> LlmResult:
        effective_model = model or "local-heuristic"
        prompt_tokens = estimate_tokens(prompt) + estimate_tokens(user_message)
        usage_key = (tenant_id, request_key or "", prompt_hash, effective_model)
        if request_key:
            with self._lock:
                existing = self._completed.get(usage_key)
            if existing is not None:
                self.metrics.increment("copilot.llm.idempotent.hit")
                return replace(existing, cached=True)
            if self.shared is not None:
                replayed = self._claim_or_replay(tenant_id, request_key)
                if replayed is not None:
                    self.metrics.increment("copilot.llm.idempotent.hit")
                    return replayed

        cache_key = self._cache_key(tenant_id, prompt_hash, effective_model, user_message)
        if self.cache is not None:
            try:
                cached_text = self.cache.get(cache_key)
            except StateStoreUnavailable:
                cached_text = None
            if cached_text is not None:
                usage = self._usage(
                    tenant_id, request_key, prompt_hash, effective_model, 0, 0, 0, True, None
                )
                self.metrics.increment("copilot.llm.cache.hit")
                return LlmResult(cached_text, "cache", effective_model, True, None, usage)

        estimated = prompt_tokens + self.max_output_tokens
        now = self._clock()
        try:
            with self._lock:
                self._admit(tenant_id, estimated, now)
        except StateStoreUnavailable as ex:
            self._state_unavailable()
            raise LlmUnavailable("LLM state store is unavailable.", 30) from ex

        try:
            text, provider, reason = await self._invoke(prompt, user_message, effective_model)
        except LlmUnavailable:
            if request_key and self.shared is not None:
                self._release_claim(tenant_id, request_key)
            try:
                with self._lock:
                    self._release(tenant_id, estimated, now)
            except StateStoreUnavailable as ex:
                self._state_unavailable()
                raise LlmUnavailable("LLM state store is unavailable.", 30) from ex
            self.metrics.increment("copilot.llm.calls", 1)
            self.metrics.increment("copilot.llm.failures")
            raise

        completion_tokens = estimate_tokens(text or "")
        try:
            with self._lock:
                self._settle(tenant_id, estimated, completion_tokens, now)
        except StateStoreUnavailable as ex:
            self._state_unavailable()
            raise LlmUnavailable("LLM state store is unavailable.", 30) from ex
        cost_micros = (prompt_tokens + completion_tokens) * self.cost_micros_per_token
        usage = self._usage(
            tenant_id,
            request_key,
            prompt_hash,
            effective_model,
            prompt_tokens,
            completion_tokens,
            cost_micros,
            False,
            reason,
        )
        try:
            self.store.record(usage)
        except Exception as ex:  # noqa: BLE001 - usage must never be silently lost
            self.metrics.increment("copilot.llm.usage.failures")
            raise LlmUnavailable("LLM usage persistence is unavailable.", 30) from ex

        self.metrics.increment(
            "copilot.llm.calls",
            1,
        )
        self.metrics.increment("copilot.llm.tokens", prompt_tokens + completion_tokens)
        self.metrics.increment("copilot.llm.cost.micros", cost_micros)
        if reason is not None:
            self.metrics.increment(f"copilot.llm.fallback.{reason}")
        if text and self.cache is not None:
            try:
                self.cache.put(cache_key, text)
            except StateStoreUnavailable:
                pass
        result = LlmResult(text, provider, effective_model, False, reason, usage)
        if request_key:
            with self._lock:
                self._completed[usage_key] = result
            if self.shared is not None:
                self._store_replay(tenant_id, request_key, result)
        return result

    async def _invoke(
        self, prompt: str, user_message: str, model: str
    ) -> tuple[str | None, str, str | None]:
        primary_id = _provider_id(self.primary, "primary")
        reason: str | None
        try:
            text = await self.primary.complete(prompt, user_message, model)
        except Exception as ex:  # noqa: BLE001 - provider failures are mapped, never leaked
            text = None
            reason = type(ex).__name__
        else:
            reason = None if text is not None else "empty"
        if text is not None:
            return text, primary_id, None
        if self.fallback is None:
            if reason == "empty":
                return None, primary_id, reason
            raise LlmUnavailable(f"Primary LLM failed: {reason}", 5)

        fallback_id = _provider_id(self.fallback, "fallback")
        try:
            fallback_text = await self.fallback.complete(prompt, user_message, model)
        except Exception as ex:  # noqa: BLE001 - all providers failed
            raise LlmUnavailable(
                f"All LLM providers failed: {reason}, {type(ex).__name__}", 5
            ) from ex
        if fallback_text is None:
            raise LlmUnavailable(f"All LLM providers failed: {reason}, empty-fallback", 5)
        return fallback_text, fallback_id, reason or "empty"

    def _admit(self, tenant_id: str, tokens: int, now: datetime) -> None:
        if self._rate is not None:
            allowed, retry_after = self._rate.acquire(tenant_id, self.per_minute_limit, now)
            if not allowed:
                self.metrics.increment("copilot.llm.rate.rejected")
                raise LlmRateLimited(
                    "The tenant exceeded the Copilot request rate limit.", retry_after
                )
        if self._budget is not None:
            if self.monthly_budget_tokens is None:
                return
            _, admitted = self._budget.reserve(tenant_id, tokens, self.monthly_budget_tokens, now)
            if not admitted:
                self.metrics.increment("copilot.llm.budget.rejected")
                raise LlmBudgetExceeded(
                    "The tenant's monthly AI token budget is exhausted.",
                    self._seconds_to_next_month(now),
                )
            return
        state = self._state(tenant_id, now)
        self._rate_limit(state, now)
        if self.monthly_budget_tokens is not None:
            if state.used_tokens + tokens > self.monthly_budget_tokens:
                self.metrics.increment("copilot.llm.budget.rejected")
                raise LlmBudgetExceeded(
                    "The tenant's monthly AI token budget is exhausted.",
                    self._seconds_to_next_month(now),
                )
            state.used_tokens += tokens

    def _rate_limit(self, state: _TenantState, now: datetime) -> None:
        if self.per_minute_limit is None:
            return
        timestamp = now.timestamp()
        while state.calls and timestamp - state.calls[0] >= 60:
            state.calls.popleft()
        if len(state.calls) >= self.per_minute_limit:
            retry_after = max(1, math.ceil(60 - (timestamp - state.calls[0])))
            self.metrics.increment("copilot.llm.rate.rejected")
            raise LlmRateLimited("The tenant exceeded the Copilot request rate limit.", retry_after)
        state.calls.append(timestamp)

    def _state(self, tenant_id: str, now: datetime) -> _TenantState:
        month = now.strftime("%Y-%m")
        state = self._states.get(tenant_id)
        if state is None or state.month != month:
            state = _TenantState(month=month)
            self._states[tenant_id] = state
        return state

    def _settle(self, tenant_id: str, estimated: int, actual: int, now: datetime) -> None:
        if self.monthly_budget_tokens is None:
            return
        if self._budget is not None:
            self._budget.settle(tenant_id, estimated, actual, now)
            return
        state = self._state(tenant_id, now)
        state.used_tokens = max(0, state.used_tokens - estimated + actual)

    def _release(self, tenant_id: str, estimated: int, now: datetime) -> None:
        if self.monthly_budget_tokens is None:
            return
        if self._budget is not None:
            self._budget.release(tenant_id, estimated, now)
            return
        state = self._state(tenant_id, now)
        state.used_tokens = max(0, state.used_tokens - estimated)

    def budget_snapshot(self, tenant_id: str) -> dict[str, int | None]:
        """Return the tenant ledger so a caller can show remaining AI budget.

        The snapshot is server-derived. A deployment that does not configure a monthly budget
        reports ``monthly_budget_tokens``/``remaining_tokens`` as ``None`` rather than inventing
        an unlimited value.
        """
        now = self._clock()
        if self._budget is not None:
            used = self._budget.used(tenant_id, now)
        else:
            with self._lock:
                state = self._state(tenant_id, now)
                used = state.used_tokens
        if self.monthly_budget_tokens is None:
            return {
                "monthly_budget_tokens": None,
                "used_tokens": used,
                "remaining_tokens": None,
            }
        return {
            "monthly_budget_tokens": self.monthly_budget_tokens,
            "used_tokens": used,
            "remaining_tokens": max(0, self.monthly_budget_tokens - used),
        }

    def _claim_key(self, tenant_id: str, request_key: str) -> str:
        digest = hashlib.sha256(request_key.encode("utf-8")).hexdigest()
        return f"awap:llm:result:{tenant_id}:{digest}"

    def _claim_or_replay(self, tenant_id: str, request_key: str) -> LlmResult | None:
        assert self.shared is not None
        key = self._claim_key(tenant_id, request_key)
        claimed = self.shared.state.execute(
            lambda client: client.set(key, "pending", nx=True, ex=900)
        )
        if claimed:
            return None
        raw = self.shared.state.execute(lambda client: client.get(key))
        if raw is not None and raw != "pending":
            return self._replay_result(str(raw))
        raise LlmUnavailable("A duplicate request is already in progress.", 1)

    def _release_claim(self, tenant_id: str, request_key: str) -> None:
        if self.shared is None:
            return
        try:
            self.shared.state.execute(
                lambda client: client.delete(self._claim_key(tenant_id, request_key))
            )
        except StateStoreUnavailable:
            pass

    def _store_replay(self, tenant_id: str, request_key: str, result: LlmResult) -> None:
        if self.shared is None:
            return
        usage = result.usage
        payload = json.dumps(
            {
                "text": result.text,
                "provider": result.provider,
                "model": result.model,
                "fallback_reason": result.fallback_reason,
                "usage": {
                    "tenant_id": usage.tenant_id,
                    "request_key": usage.request_key,
                    "prompt_hash": usage.prompt_hash,
                    "model": usage.model,
                    "prompt_tokens": usage.prompt_tokens,
                    "completion_tokens": usage.completion_tokens,
                    "cost_micros": usage.cost_micros,
                    "cached": usage.cached,
                    "fallback_reason": usage.fallback_reason,
                    "occurred_at": usage.occurred_at.isoformat(),
                },
            },
            sort_keys=True,
        )
        self.shared.state.execute(
            lambda client: client.set(self._claim_key(tenant_id, request_key), payload, ex=900)
        )

    @staticmethod
    def _replay_result(raw: str) -> LlmResult:
        payload = json.loads(raw)
        data = payload["usage"]
        usage = LlmUsage(
            tenant_id=data["tenant_id"],
            request_key=data["request_key"],
            prompt_hash=data["prompt_hash"],
            model=data["model"],
            prompt_tokens=int(data["prompt_tokens"]),
            completion_tokens=int(data["completion_tokens"]),
            cost_micros=int(data["cost_micros"]),
            cached=True,
            fallback_reason=data.get("fallback_reason"),
            occurred_at=datetime.fromisoformat(data["occurred_at"]),
        )
        return LlmResult(
            payload.get("text"),
            payload["provider"],
            payload["model"],
            True,
            payload.get("fallback_reason"),
            usage,
        )

    def _state_unavailable(self) -> None:
        self.metrics.increment("copilot.llm.store.unavailable")

    @staticmethod
    def _seconds_to_next_month(now: datetime) -> int:
        if now.month == 12:
            next_month = now.replace(
                year=now.year + 1, month=1, day=1, hour=0, minute=0, second=0, microsecond=0
            )
        else:
            next_month = now.replace(
                month=now.month + 1, day=1, hour=0, minute=0, second=0, microsecond=0
            )
        return max(1, math.ceil((next_month - now).total_seconds()))

    @staticmethod
    def _cache_key(tenant_id: str, prompt_hash: str, model: str, message: str) -> str:
        digest = hashlib.sha256(message.encode("utf-8")).hexdigest()
        return f"{tenant_id}:{prompt_hash}:{model}:{digest}"

    @staticmethod
    def _usage(
        tenant_id: str,
        request_key: str | None,
        prompt_hash: str,
        model: str,
        prompt_tokens: int,
        completion_tokens: int,
        cost_micros: int,
        cached: bool,
        fallback_reason: str | None,
    ) -> LlmUsage:
        return LlmUsage(
            tenant_id=tenant_id,
            request_key=request_key or "",
            prompt_hash=prompt_hash,
            model=model,
            prompt_tokens=prompt_tokens,
            completion_tokens=completion_tokens,
            cost_micros=cost_micros,
            cached=cached,
            fallback_reason=fallback_reason,
        )
