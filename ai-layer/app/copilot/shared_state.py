"""Shared Redis-backed state for the multi-replica AI layer (issue #408).

The AI layer used to keep the monthly token budget, per-minute rate limit, response cache and
async job registry in process memory. With two replicas every limit was doubled, the cache hit
rate was halved and a job created on replica A could not be polled on replica B.

This module keeps the existing in-memory implementations for tests and dev but adds Redis
implementations behind the same duck-typed interfaces:

- :class:`RedisUsageStore` — idempotent usage rows and the monthly totals,
- :class:`RedisBudget` — atomic admission of an estimated token reservation,
- :class:`RedisRateLimiter` — a fixed-window per-tenant request limit,
- :class:`RedisLlmCache` — the gateway prompt/response cache,
- :class:`RedisResponseCache` — the agent's whole-response cache,
- :class:`RedisJobStore` — cross-replica async jobs.

Every Redis call goes through :class:`RedisState`, which applies a short timeout and a circuit
breaker. Failures are surfaced as :class:`StateStoreUnavailable`; the gateway maps that to
``LlmUnavailable`` so an unmetered provider call is never made while the ledger is unreachable
(fail closed).

The budget reservation uses the atomicity of a single ``INCRBY``: the reservation is admitted only
when the post-increment value is within the limit, and a rejected increment is rolled back. Because
Redis serialises increments, concurrent replicas can never admit more than the limit; a Lua script
is not required for this invariant and would only reduce round trips.
"""

from __future__ import annotations

import hashlib
import json
import time
import uuid
from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any, Protocol

from app.config import (
    cache_backend,
    job_backend,
    redis_url,
    usage_backend,
)
from app.copilot.jobs import CopilotJob, JobStatus, JobStore
from app.copilot.models import CopilotRequest, CopilotResponse, SecurityContext
from app.copilot.usage import LlmUsage

DAY = 24 * 60 * 60
USAGE_TTL_SECONDS = 40 * DAY


class StateStoreUnavailable(RuntimeError):
    """The shared state store could not be reached; callers must fail closed."""


class RedisClientProtocol(Protocol):
    def get(self, name: str) -> Any: ...
    def set(self, name: str, value: Any, nx: bool = False, ex: int | None = None) -> Any: ...
    def setex(self, name: str, time: int, value: Any) -> Any: ...
    def incrby(self, name: str, amount: int) -> int: ...
    def decrby(self, name: str, amount: int) -> int: ...
    def expire(self, name: str, seconds: int) -> Any: ...
    def hset(self, name: str, key: str, value: str) -> Any: ...
    def hgetall(self, name: str) -> dict[str, str]: ...
    def delete(self, *names: str) -> Any: ...
    def keys(self, pattern: str) -> list[str]: ...


def _digest(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


class RedisState:
    """Thin synchronous Redis wrapper with a timeout and a fail-fast circuit breaker."""

    def __init__(
        self,
        client: RedisClientProtocol,
        *,
        breaker_seconds: float = 5.0,
        clock: Any | None = None,
    ) -> None:
        self.client = client
        self.breaker_seconds = max(0.0, breaker_seconds)
        self._clock = clock or time.monotonic
        self._open_until = 0.0

    @property
    def available(self) -> bool:
        return self._clock() >= self._open_until

    def execute(self, operation: Any) -> Any:
        if not self.available:
            raise StateStoreUnavailable("The shared state breaker is open.")
        try:
            return operation(self.client)
        except Exception as ex:  # noqa: BLE001 - every client error is a fail-closed signal
            self._open_until = self._clock() + self.breaker_seconds
            raise StateStoreUnavailable(str(ex)) from ex


def _month(now: datetime) -> str:
    return now.astimezone(UTC).strftime("%Y-%m")


def _usage_json(usage: LlmUsage) -> str:
    return json.dumps(
        {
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
        sort_keys=True,
    )


def _usage_from_json(raw: str) -> LlmUsage:
    payload = json.loads(raw)
    return LlmUsage(
        tenant_id=payload["tenant_id"],
        request_key=payload["request_key"],
        prompt_hash=payload["prompt_hash"],
        model=payload["model"],
        prompt_tokens=int(payload["prompt_tokens"]),
        completion_tokens=int(payload["completion_tokens"]),
        cost_micros=int(payload["cost_micros"]),
        cached=bool(payload["cached"]),
        fallback_reason=payload.get("fallback_reason"),
        occurred_at=datetime.fromisoformat(payload["occurred_at"]),
    )


class RedisUsageStore:
    """Idempotent usage ledger shared by every replica."""

    def __init__(self, state: RedisState, ttl_seconds: int = USAGE_TTL_SECONDS) -> None:
        self.state = state
        self.ttl_seconds = max(1, ttl_seconds)

    @staticmethod
    def _row_key(usage: LlmUsage) -> str:
        identity = f"{usage.tenant_id}|{usage.request_key}|{usage.prompt_hash}|{usage.model}"
        return _digest(identity)

    def record(self, usage: LlmUsage) -> bool:
        row_key = self._row_key(usage)
        ledger = f"awap:llm:usage:{usage.tenant_id}"
        created = self.state.execute(
            lambda client: client.set(f"{ledger}:row:{row_key}", "1", nx=True, ex=self.ttl_seconds)
        )
        if not created:
            return False
        self.state.execute(lambda client: client.hset(ledger, row_key, _usage_json(usage)))
        self.state.execute(lambda client: client.expire(ledger, self.ttl_seconds))
        return True

    def rows(self, tenant_id: str) -> list[LlmUsage]:
        raw = self.state.execute(lambda client: client.hgetall(f"awap:llm:usage:{tenant_id}"))
        return [_usage_from_json(value) for value in raw.values()]

    def total_tokens(self, tenant_id: str) -> int:
        return sum(row.prompt_tokens + row.completion_tokens for row in self.rows(tenant_id))

    def reconcile(self, tenant_id: str) -> dict[str, int]:
        rows = self.rows(tenant_id)
        return {
            "rows": len(rows),
            "tokens": sum(row.prompt_tokens + row.completion_tokens for row in rows),
            "cost_micros": sum(row.cost_micros for row in rows),
        }


class RedisBudget:
    """Atomic estimated-token reservation shared by every replica."""

    def __init__(self, state: RedisState, ttl_seconds: int = USAGE_TTL_SECONDS) -> None:
        self.state = state
        self.ttl_seconds = max(1, ttl_seconds)

    @staticmethod
    def _key(tenant_id: str, now: datetime) -> str:
        return f"awap:llm:budget:{tenant_id}:{_month(now)}"

    def reserve(
        self, tenant_id: str, estimate: int, limit: int | None, now: datetime
    ) -> tuple[int, bool]:
        key = self._key(tenant_id, now)
        used = int(self.state.execute(lambda client: client.incrby(key, estimate)))
        self.state.execute(lambda client: client.expire(key, self.ttl_seconds))
        if limit is not None and used > limit:
            self.state.execute(lambda client: client.decrby(key, estimate))
            return max(0, used - estimate), False
        return used, True

    def release(self, tenant_id: str, estimate: int, now: datetime) -> None:
        key = self._key(tenant_id, now)
        self.state.execute(lambda client: client.decrby(key, estimate))

    def settle(self, tenant_id: str, estimate: int, actual: int, now: datetime) -> None:
        key = self._key(tenant_id, now)
        delta = actual - estimate
        if delta:
            self.state.execute(lambda client: client.incrby(key, delta))
        self.state.execute(lambda client: client.expire(key, self.ttl_seconds))

    def used(self, tenant_id: str, now: datetime) -> int:
        raw = self.state.execute(lambda client: client.get(self._key(tenant_id, now)))
        return int(raw or 0)


class RedisRateLimiter:
    """Fixed-window per-tenant request limiter shared by every replica."""

    def __init__(self, state: RedisState) -> None:
        self.state = state

    @staticmethod
    def _key(tenant_id: str, now: datetime) -> str:
        return f"awap:llm:rate:{tenant_id}:{int(now.timestamp() // 60)}"

    def acquire(self, tenant_id: str, limit: int | None, now: datetime) -> tuple[bool, int]:
        key = self._key(tenant_id, now)
        count = int(self.state.execute(lambda client: client.incrby(key, 1)))
        if count == 1:
            self.state.execute(lambda client: client.expire(key, 61))
        if limit is not None and count > limit:
            retry_after = max(1, 60 - int(now.timestamp()) % 60)
            return False, retry_after
        return True, 0


class RedisLlmCache:
    """Tenant-scoped prompt/response cache shared by every replica."""

    def __init__(self, state: RedisState, ttl_seconds: float) -> None:
        self.state = state
        self.ttl_seconds = max(0.0, ttl_seconds)

    @property
    def enabled(self) -> bool:
        return self.ttl_seconds > 0

    def get(self, key: str) -> str | None:
        if not key or not self.enabled:
            return None
        value = self.state.execute(lambda client: client.get(f"awap:llm:cache:{key}"))
        return None if value is None else str(value)

    def put(self, key: str, text: str) -> None:
        if not key or not self.enabled or not text:
            return
        self.state.execute(
            lambda client: client.setex(
                f"awap:llm:cache:{key}", max(1, int(self.ttl_seconds)), text
            )
        )


class RedisResponseCache:
    """Whole Copilot response cache shared by every replica (issue #290 cache)."""

    def __init__(self, state: RedisState, ttl_seconds: float) -> None:
        self.state = state
        self.ttl_seconds = max(0.0, ttl_seconds)

    @property
    def enabled(self) -> bool:
        return self.ttl_seconds > 0

    def get(self, key: str) -> CopilotResponse | None:
        if not key or not self.enabled:
            return None
        raw = self.state.execute(lambda client: client.get(f"awap:copilot:cache:{key}"))
        if not raw:
            return None
        try:
            return CopilotResponse.model_validate_json(str(raw))
        except Exception:  # noqa: BLE001 - a corrupt entry is a miss, never a crash
            return None

    def put(self, key: str, response: CopilotResponse) -> None:
        if not key or not self.enabled:
            return
        self.state.execute(
            lambda client: client.setex(
                f"awap:copilot:cache:{key}",
                max(1, int(self.ttl_seconds)),
                response.model_dump_json(),
            )
        )

    def clear(self) -> None:
        keys = self.state.execute(lambda client: client.keys("awap:copilot:cache:*"))
        if keys:
            self.state.execute(lambda client: client.delete(*keys))

    def __len__(self) -> int:
        return len(self.state.execute(lambda client: client.keys("awap:copilot:cache:*")))


class RedisJobStore(JobStore):
    """Tenant/user-scoped async job registry readable from any replica."""

    def __init__(
        self,
        state: RedisState,
        ttl_seconds: float = 3_600.0,
        max_jobs: int = 1_000,
    ) -> None:
        self.state = state
        self.ttl_seconds = max(1, int(ttl_seconds))
        self.max_jobs = max(1, max_jobs)

    @staticmethod
    def _key(tenant_id: str, job_id: str) -> str:
        return f"awap:job:{tenant_id}:{job_id}"

    @staticmethod
    def _idempotency_key(tenant_id: str, key: str) -> str:
        return f"awap:job:idem:{tenant_id}:{_digest(key)}"

    def _save(self, job: CopilotJob) -> None:
        self.state.execute(
            lambda client: client.setex(f"awap:job:index:{job.id}", self.ttl_seconds, job.tenant_id)
        )
        payload = json.dumps(
            {
                "id": job.id,
                "tenant_id": job.tenant_id,
                "user_id": job.user_id,
                "request": job.request.model_dump(mode="json"),
                "security": job.security.model_dump(mode="json"),
                "status": job.status.value,
                "result": job.result.model_dump(mode="json") if job.result else None,
                "error": job.error,
                "prompt_version": job.prompt_version,
                "prompt_hash": job.prompt_hash,
                "queue_wait_ms": job.queue_wait_ms,
                "created_at": job.created_at,
                "updated_at": job.updated_at,
            },
            sort_keys=True,
        )
        self.state.execute(
            lambda client: client.setex(self._key(job.tenant_id, job.id), self.ttl_seconds, payload)
        )

    def _load(self, tenant_id: str, job_id: str) -> CopilotJob | None:
        raw = self.state.execute(lambda client: client.get(self._key(tenant_id, job_id)))
        if not raw:
            return None
        try:
            payload = json.loads(str(raw))
            return CopilotJob(
                id=payload["id"],
                tenant_id=payload["tenant_id"],
                user_id=payload["user_id"],
                request=CopilotRequest.model_validate(payload["request"]),
                security=SecurityContext.model_validate(payload["security"]),
                status=JobStatus(payload["status"]),
                result=(
                    CopilotResponse.model_validate(payload["result"])
                    if payload.get("result")
                    else None
                ),
                error=payload.get("error"),
                prompt_version=payload["prompt_version"],
                prompt_hash=payload.get("prompt_hash"),
                queue_wait_ms=payload.get("queue_wait_ms"),
                created_at=float(payload["created_at"]),
                updated_at=float(payload["updated_at"]),
            )
        except Exception:  # noqa: BLE001 - corrupt entries behave like expired jobs
            return None

    def submit(self, request: CopilotRequest, security: SecurityContext) -> CopilotJob:
        if request.idempotency_key:
            existing_id = self.state.execute(
                lambda client: client.get(
                    self._idempotency_key(security.tenant_id, request.idempotency_key or "")
                )
            )
            if existing_id:
                existing = self._load(security.tenant_id, str(existing_id))
                if existing is not None:
                    return existing
        job = CopilotJob(
            id=str(uuid.uuid4()),
            tenant_id=security.tenant_id,
            user_id=security.user_id,
            request=request,
            security=security,
        )
        self._save(job)
        if request.idempotency_key:
            self.state.execute(
                lambda client: client.set(
                    self._idempotency_key(security.tenant_id, request.idempotency_key or ""),
                    job.id,
                    ex=self.ttl_seconds,
                )
            )
        return job

    def get(self, job_id: str, tenant_id: str, user_id: str) -> CopilotJob | None:
        job = self._load(tenant_id, job_id)
        if job is None or job.tenant_id != tenant_id or job.user_id != user_id:
            return None
        return job

    def cancel(self, job_id: str, tenant_id: str, user_id: str) -> CopilotJob | None:
        job = self.get(job_id, tenant_id, user_id)
        if job is None:
            return None
        if job.status in {JobStatus.QUEUED, JobStatus.RUNNING}:
            job.status = JobStatus.CANCELLED
            job.updated_at = time.time()
            self._save(job)
        return job

    def mark_running(self, job_id: str) -> CopilotJob | None:
        return self._update(job_id, self._running)

    def _tenant_of(self, job_id: str) -> str:
        value = self.state.execute(lambda client: client.get(f"awap:job:index:{job_id}"))
        return "" if value is None else str(value)

    @staticmethod
    def _running(job: CopilotJob) -> None:
        if job.status != JobStatus.QUEUED:
            return
        job.status = JobStatus.RUNNING
        job.queue_wait_ms = round(max(0.0, (time.time() - job.created_at) * 1_000.0), 3)
        job.updated_at = time.time()

    def mark_succeeded(self, job_id: str, result: CopilotResponse) -> CopilotJob | None:
        return self._update(job_id, lambda job: self._succeed(job, result))

    def mark_failed(self, job_id: str, error: str) -> CopilotJob | None:
        return self._update(job_id, lambda job: self._fail(job, error))

    def _update(self, job_id: str, mutator: Any) -> CopilotJob | None:
        job = self._load(self._tenant_of(job_id), job_id)
        if job is None:
            return None
        mutator(job)
        self._save(job)
        return job

    @staticmethod
    def _succeed(job: CopilotJob, result: CopilotResponse) -> None:
        if job.status == JobStatus.CANCELLED:
            return
        job.status = JobStatus.SUCCEEDED
        job.result = result
        job.prompt_hash = result.prompt_hash
        job.updated_at = time.time()

    @staticmethod
    def _fail(job: CopilotJob, error: str) -> None:
        if job.status == JobStatus.CANCELLED:
            return
        job.status = JobStatus.FAILED
        job.error = error[:500]
        job.updated_at = time.time()

    def prune(self) -> int:
        return 0


@dataclass
class SharedState:
    """The selected Redis components; ``None`` means that component stays in memory."""

    state: RedisState
    usage: RedisUsageStore | None = None
    budget: RedisBudget | None = None
    rate: RedisRateLimiter | None = None
    cache: RedisLlmCache | None = None
    jobs: RedisJobStore | None = None


def _redis_client(url: str) -> RedisClientProtocol:
    import redis

    return redis.Redis.from_url(
        url,
        decode_responses=True,
        socket_timeout=0.2,
        socket_connect_timeout=0.2,
        retry_on_timeout=False,
        health_check_interval=0,
    )


def build_shared_state() -> SharedState | None:
    """Build the configured Redis components; ``None`` when every backend is memory."""
    usage = usage_backend()
    cache = cache_backend()
    jobs = job_backend()
    if usage == "memory" and cache == "memory" and jobs == "memory":
        return None
    url = redis_url()
    if not url:
        raise StateStoreUnavailable(
            "REDIS_URL is required when AI_USAGE_STORE/AI_CACHE_BACKEND/AI_JOB_STORE select redis."
        )
    state = RedisState(_redis_client(url))
    return SharedState(
        state=state,
        usage=RedisUsageStore(state) if usage == "redis" else None,
        budget=RedisBudget(state) if usage == "redis" else None,
        rate=RedisRateLimiter(state) if usage == "redis" else None,
        cache=RedisLlmCache(state, 30.0) if cache == "redis" else None,
        jobs=RedisJobStore(state) if jobs == "redis" else None,
    )
