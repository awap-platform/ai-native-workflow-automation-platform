"""Shared Redis state tests (issue #408), exercised against a deterministic fake client.

The fake implements only the commands the AI layer uses, so the same test suite runs without a
Redis binary in CI; the real client is a thin wrapper around these semantics.
"""

from __future__ import annotations

import asyncio
import time
from datetime import UTC, datetime
from fnmatch import fnmatch

import pytest
from fastapi.testclient import TestClient

from app.config import validate_state_configuration
from app.copilot import prometheus_metrics
from app.copilot.jobs import JobStatus
from app.copilot.llm_gateway import (
    LlmBudgetExceeded,
    LlmGateway,
    LlmRateLimited,
    LlmUnavailable,
    LlmUsage,
)
from app.copilot.metrics import CopilotMetrics
from app.copilot.models import CopilotAction, CopilotRequest, CopilotResponse, SecurityContext
from app.copilot.shared_state import (
    RedisBudget,
    RedisJobStore,
    RedisLlmCache,
    RedisRateLimiter,
    RedisResponseCache,
    RedisState,
    RedisUsageStore,
    SharedState,
    StateStoreUnavailable,
    build_shared_state,
)
from app.main import app


class FakeRedis:
    """Minimal in-memory Redis with the exact commands used by :mod:`shared_state`."""

    def __init__(self) -> None:
        self.values: dict[str, str] = {}
        self.hashes: dict[str, dict[str, str]] = {}
        self.expiry: dict[str, float] = {}
        self.offset = 0.0

    def advance(self, seconds: float) -> None:
        self.offset += seconds

    def _now(self) -> float:
        return time.monotonic() + self.offset

    def _alive(self, name: str) -> bool:
        expires_at = self.expiry.get(name)
        if expires_at is not None and expires_at <= self._now():
            self.values.pop(name, None)
            self.hashes.pop(name, None)
            self.expiry.pop(name, None)
            return False
        return True

    def get(self, name: str) -> str | None:
        self._alive(name)
        return self.values.get(name)

    def set(self, name: str, value: str, nx: bool = False, ex: int | None = None):
        self._alive(name)
        if nx and name in self.values:
            return None
        self.values[name] = str(value)
        if ex is not None:
            self.expiry[name] = self._now() + ex
        return True

    def setex(self, name: str, ttl: int, value: str):
        self.values[name] = str(value)
        self.expiry[name] = self._now() + ttl
        return True

    def incrby(self, name: str, amount: int) -> int:
        self._alive(name)
        self.values[name] = str(int(self.values.get(name, "0")) + amount)
        return int(self.values[name])

    def decrby(self, name: str, amount: int) -> int:
        return self.incrby(name, -amount)

    def expire(self, name: str, seconds: int):
        if name in self.values or name in self.hashes:
            self.expiry[name] = self._now() + seconds
        return True

    def hset(self, name: str, key: str, value: str):
        self.hashes.setdefault(name, {})[key] = str(value)
        return 1

    def hgetall(self, name: str) -> dict[str, str]:
        self._alive(name)
        return dict(self.hashes.get(name, {}))

    def delete(self, *names: str):
        removed = 0
        for name in names:
            removed += int(self.values.pop(name, None) is not None)
            removed += int(self.hashes.pop(name, None) is not None)
            self.expiry.pop(name, None)
        return removed

    def keys(self, pattern: str) -> list[str]:
        return [name for name in list(self.values) if self._alive(name) and fnmatch(name, pattern)]


class FailingRedis(FakeRedis):
    def _fail(self, *args: object, **kwargs: object) -> None:
        raise ConnectionError("redis down")

    get = _fail  # type: ignore[assignment]
    set = _fail  # type: ignore[assignment]
    incrby = _fail  # type: ignore[assignment]
    hset = _fail  # type: ignore[assignment]
    expire = _fail  # type: ignore[assignment]


def shared(fake: FakeRedis, *, jobs: bool = False, cache_ttl: float = 60.0) -> SharedState:
    state = RedisState(fake)
    return SharedState(
        state=state,
        usage=RedisUsageStore(state),
        budget=RedisBudget(state),
        rate=RedisRateLimiter(state),
        cache=RedisLlmCache(state, cache_ttl),
        jobs=RedisJobStore(state) if jobs else None,
    )


def usage(tenant: str = "tenant-a", key: str = "r-1") -> LlmUsage:
    return LlmUsage(tenant, key, "h", "gpt", 2, 3, 10, False, None)


class FakeLlm:
    provider_id = "primary"

    def __init__(self, text: str | None = "answer") -> None:
        self.text = text
        self.calls = 0

    async def complete(self, prompt: str, user_message: str, model: str) -> str | None:
        self.calls += 1
        return self.text


class Clock:
    def __init__(self) -> None:
        self.value = datetime(2026, 11, 15, 12, 0, tzinfo=UTC)

    def __call__(self) -> datetime:
        return self.value


def gateway(shared_state: SharedState, primary: FakeLlm, **overrides: object) -> LlmGateway:
    arguments: dict[str, object] = {
        "monthly_budget_tokens": 10,
        "per_minute_limit": 10,
        "cache_ttl_seconds": 60.0,
        "max_output_tokens": 4,
        "cost_micros_per_token": 2,
        "metrics": CopilotMetrics(),
        "clock": Clock(),
        "shared": shared_state,
    }
    arguments.update(overrides)
    return LlmGateway(primary, **arguments)  # type: ignore[arg-type]


def call(instance: LlmGateway, tenant: str = "tenant-a", message: str = "hello", **kwargs: str):
    return asyncio.run(
        instance.complete("system", message, "gpt", tenant_id=tenant, prompt_hash="hash", **kwargs)
    )


# ------------------------------------------------------------------ usage/budget/rate


def test_usage_rows_are_idempotent_and_reconciled() -> None:
    store = RedisUsageStore(RedisState(FakeRedis()))

    assert store.record(usage()) is True
    assert store.record(usage()) is False
    assert store.total_tokens("tenant-a") == 5
    assert store.reconcile("tenant-a") == {"rows": 1, "tokens": 5, "cost_micros": 10}
    assert store.rows("tenant-b") == []


def test_budget_reservation_is_atomic_and_released_on_reject() -> None:
    budget = RedisBudget(RedisState(FakeRedis()))
    clock = Clock()

    used, admitted = budget.reserve("tenant-a", 60, 100, clock())
    assert admitted is True
    assert used == 60

    used, admitted = budget.reserve("tenant-a", 50, 100, clock())
    assert admitted is False
    assert used == 60
    assert budget.used("tenant-a", clock()) == 60


def test_budget_release_settle_and_month_rollover() -> None:
    budget = RedisBudget(RedisState(FakeRedis()))
    clock = Clock()

    budget.reserve("tenant-a", 10, 100, clock())
    budget.release("tenant-a", 10, clock())
    assert budget.used("tenant-a", clock()) == 0

    budget.reserve("tenant-a", 10, 100, clock())
    budget.settle("tenant-a", 10, 4, clock())
    assert budget.used("tenant-a", clock()) == 4

    next_month = datetime(2026, 12, 1, 0, 0, tzinfo=UTC)
    assert budget.used("tenant-a", next_month) == 0


def test_rate_limit_is_per_window() -> None:
    limiter = RedisRateLimiter(RedisState(FakeRedis()))
    clock = Clock()

    assert limiter.acquire("tenant-a", 2, clock())[0] is True
    assert limiter.acquire("tenant-a", 2, clock())[0] is True
    allowed, retry_after = limiter.acquire("tenant-a", 2, clock())
    assert allowed is False
    assert retry_after >= 1

    clock.value = datetime(2026, 11, 15, 12, 1, 5, tzinfo=UTC)
    assert limiter.acquire("tenant-a", 2, clock())[0] is True


def test_cache_isolates_tenants_and_expires() -> None:
    fake = FakeRedis()
    cache = RedisLlmCache(RedisState(fake), ttl_seconds=5)

    cache.put("tenant-a:hash", "answer-a")
    cache.put("tenant-b:hash", "answer-b")
    assert cache.get("tenant-a:hash") == "answer-a"
    assert cache.get("tenant-b:hash") == "answer-b"
    assert cache.get("missing") is None

    fake.advance(6)
    assert cache.get("tenant-a:hash") is None


def test_response_cache_round_trips_and_ignores_corruption() -> None:
    fake = FakeRedis()
    cache = RedisResponseCache(RedisState(fake), ttl_seconds=60)
    response = CopilotResponse(
        answer="hello",
        action=CopilotAction.CHAT,
        confidence=0.9,
        prompt_key="chat",
        prompt_version="v1",
        prompt_hash="hash",
        correlation_id="corr",
    )

    cache.put("tenant-a:key", response)
    restored = cache.get("tenant-a:key")
    assert restored is not None
    assert restored.answer == "hello"
    assert cache.get("tenant-b:key") is None

    fake.values["awap:copilot:cache:tenant-a:key"] = "{not json"
    assert cache.get("tenant-a:key") is None
    assert cache.clear() is None
    assert cache.get("tenant-a:key") is None


# ------------------------------------------------------------------ jobs


def security(tenant: str = "tenant-a", user: str = "user-1") -> SecurityContext:
    return SecurityContext(tenant_id=tenant, user_id=user, role="TENANT_ADMIN")


def test_jobs_are_shared_across_replicas_and_tenant_scoped() -> None:
    fake = FakeRedis()
    state = RedisState(fake)
    replica_a = RedisJobStore(state)
    replica_b = RedisJobStore(state)
    request = CopilotRequest(message="hello", idempotency_key="same")

    job = replica_a.submit(request, security())
    from_b = replica_b.get(job.id, "tenant-a", "user-1")
    assert from_b is not None
    assert from_b.id == job.id

    assert replica_b.get(job.id, "tenant-b", "user-1") is None
    assert replica_b.get(job.id, "tenant-a", "other-user") is None
    assert replica_b.submit(request, security()).id == job.id


def test_job_state_transitions_are_visible_across_replicas() -> None:
    fake = FakeRedis()
    state = RedisState(fake)
    replica_a = RedisJobStore(state)
    replica_b = RedisJobStore(state)
    job = replica_a.submit(CopilotRequest(message="hello"), security())

    running = replica_b.mark_running(job.id)
    assert running is not None
    assert running.status == JobStatus.RUNNING
    assert running.queue_wait_ms is not None

    response = CopilotResponse(
        answer="done",
        action=CopilotAction.CHAT,
        confidence=0.9,
        prompt_key="chat",
        prompt_version="v1",
        prompt_hash="hash",
        correlation_id="corr",
    )
    assert replica_b.mark_succeeded(job.id, response).status == JobStatus.SUCCEEDED
    assert replica_a.get(job.id, "tenant-a", "user-1").result.answer == "done"

    # A cancelled job keeps its terminal state and is not overwritten by a late completion.
    second = replica_a.submit(CopilotRequest(message="second"), security())
    assert replica_b.cancel(second.id, "tenant-a", "user-1").status == JobStatus.CANCELLED
    assert replica_b.mark_succeeded(second.id, response).status == JobStatus.CANCELLED

    third = replica_a.submit(CopilotRequest(message="third"), security())
    assert replica_b.mark_failed(third.id, "boom").status == JobStatus.FAILED
    assert replica_a.get(third.id, "tenant-a", "user-1").error == "boom"


def test_a_corrupt_job_entry_behaves_like_an_expired_job() -> None:
    fake = FakeRedis()
    store = RedisJobStore(RedisState(fake))
    job = store.submit(CopilotRequest(message="hello"), security())
    fake.values[f"awap:job:tenant-a:{job.id}"] = "{not json"
    assert store.get(job.id, "tenant-a", "user-1") is None


# ------------------------------------------------------------------ fail-closed and config


def test_the_breaker_fails_closed_without_hammering_redis() -> None:
    fake = FailingRedis()
    state = RedisState(fake, breaker_seconds=60)
    store = RedisUsageStore(state)

    with pytest.raises(StateStoreUnavailable):
        store.record(usage())
    assert state.available is False
    with pytest.raises(StateStoreUnavailable):
        store.record(usage())


def test_gateway_fails_closed_when_the_store_is_down() -> None:
    primary = FakeLlm()
    instance = gateway(shared(FailingRedis()), primary)

    with pytest.raises(LlmUnavailable):
        call(instance)
    assert primary.calls == 0
    assert instance.metrics.snapshot()["copilot.llm.store.unavailable"] >= 1


def test_two_replicas_share_one_budget() -> None:
    shared_state = shared(FakeRedis())
    first = gateway(shared_state, FakeLlm(), monthly_budget_tokens=9)
    second = gateway(shared_state, FakeLlm(), monthly_budget_tokens=9)

    first_result = call(first, message="first")
    assert first_result.text == "answer"

    with pytest.raises(LlmBudgetExceeded):
        call(second, message="second")


def test_two_replicas_share_one_rate_limit() -> None:
    shared_state = shared(FakeRedis())
    first = gateway(shared_state, FakeLlm(), per_minute_limit=1, monthly_budget_tokens=1_000)
    second = gateway(shared_state, FakeLlm(), per_minute_limit=1, monthly_budget_tokens=1_000)

    call(first, message="first")
    with pytest.raises(LlmRateLimited):
        call(second, message="second")


def test_two_replicas_share_the_prompt_cache() -> None:
    shared_state = shared(FakeRedis())
    first_primary = FakeLlm()
    second_primary = FakeLlm()
    first = gateway(shared_state, first_primary)
    second = gateway(shared_state, second_primary)

    assert call(first).cached is False
    assert call(second).cached is True
    assert second_primary.calls == 0


def test_two_replicas_share_idempotent_request_results() -> None:
    shared_state = shared(FakeRedis())
    first_primary = FakeLlm()
    second_primary = FakeLlm()
    first = gateway(shared_state, first_primary, cache_ttl_seconds=0.0)
    second = gateway(shared_state, second_primary, cache_ttl_seconds=0.0)

    original = call(first, request_key="req-1")
    replay = call(second, request_key="req-1")

    assert replay.cached is True
    assert replay.text == original.text
    assert second_primary.calls == 0


def test_shared_state_build_requires_a_url(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_USAGE_STORE", "redis")
    monkeypatch.delenv("REDIS_URL", raising=False)
    with pytest.raises(StateStoreUnavailable):
        build_shared_state()

    for variable in ("AI_USAGE_STORE", "AI_CACHE_BACKEND", "AI_JOB_STORE"):
        monkeypatch.setenv(variable, "memory")
    assert build_shared_state() is None


def test_production_refuses_memory_state(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("ENVIRONMENT", "prod")
    monkeypatch.setenv("AI_USAGE_STORE", "memory")
    monkeypatch.setenv("AI_CACHE_BACKEND", "memory")
    monkeypatch.setenv("AI_JOB_STORE", "memory")
    with pytest.raises(RuntimeError, match="must select redis"):
        validate_state_configuration()

    monkeypatch.setenv("AI_USAGE_STORE", "sqlite")
    monkeypatch.setenv("ENVIRONMENT", "dev")
    with pytest.raises(RuntimeError, match="Unknown shared-state backend"):
        validate_state_configuration()


def test_prometheus_metrics_are_exposed() -> None:
    CopilotMetrics().increment("copilot.llm.calls")
    prometheus_metrics.record_observation("copilot.request.duration", 12.0)

    response = TestClient(app).get("/metrics")

    assert response.status_code == 200
    assert "awap_ai_llm_calls_total" in response.text
    assert "awap_ai_copilot_observation_seconds" in response.text
