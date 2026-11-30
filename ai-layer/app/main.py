"""FastAPI application entry point for the AWAP AI Layer."""

import os
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request, Response
from fastapi.responses import JSONResponse
from prometheus_client import CONTENT_TYPE_LATEST, generate_latest

from app.api.copilot import router as copilot_router
from app.api.health import router as health_router
from app.config import (
    SERVICE_VERSION,
    validate_security_configuration,
    validate_state_configuration,
)
from app.copilot.agent import build_default_agent
from app.copilot.llm_gateway import LlmBudgetExceeded, LlmRateLimited, LlmUnavailable
from app.grpc_server import build_server
from app.observability import CorrelationIdMiddleware, configure_logging

configure_logging()


@asynccontextmanager
async def lifespan(application: FastAPI) -> AsyncIterator[None]:
    """Start the gRPC transport when `AI_GRPC_PORT` is configured (issue #291)."""
    validate_security_configuration()
    # Issue #408: refuse per-replica budgets/caches/jobs behind a load balancer.
    validate_state_configuration()
    grpc_server = None
    port = os.getenv("AI_GRPC_PORT", "").strip()
    if port:
        grpc_server, _bound = build_server(
            application.state.copilot_agent,
            host=os.getenv("AI_GRPC_HOST", "0.0.0.0"),
            port=int(port),
            service_token=os.getenv("AI_LAYER_SERVICE_TOKEN") or None,
        )
        grpc_server.start()
    try:
        yield
    finally:
        if grpc_server is not None:
            grpc_server.stop(grace=0)


app = FastAPI(
    title="AWAP AI Layer",
    version=SERVICE_VERSION,
    description=(
        "Health/readiness contract plus the Phase 2 AI Copilot, permission-checked tool "
        "execution, HITL safeguards, model routing and tenant-scoped knowledge search."
    ),
    openapi_url="/api/v1/openapi.json",
    lifespan=lifespan,
)

app.state.copilot_agent = build_default_agent()
app.add_middleware(CorrelationIdMiddleware)
app.include_router(health_router, prefix="/api/v1")
app.include_router(copilot_router, prefix="/api/v1")


@app.get("/metrics", include_in_schema=False)
def prometheus_metrics() -> Response:
    """Prometheus scrape endpoint (issue #408); the AI layer is network-isolated (#401)."""
    return Response(content=generate_latest(), media_type=CONTENT_TYPE_LATEST)


def _remaining_tokens(request: Request) -> int | None:
    """Read the tenant ledger so the 429 body states the remaining amount (Phase 9)."""
    agent = getattr(request.app.state, "copilot_agent", None)
    tenant_id = request.headers.get("x-tenant-id", "")
    if agent is None or not tenant_id:
        return None
    try:
        snapshot = agent.llm_gateway.budget_snapshot(tenant_id)
    except Exception:  # pragma: no cover - a broken ledger must not hide the 429
        return None
    remaining = snapshot.get("remaining_tokens")
    return remaining if isinstance(remaining, int) else None


@app.exception_handler(LlmBudgetExceeded)
async def _llm_budget_exceeded(request: Request, exc: LlmBudgetExceeded) -> JSONResponse:
    remaining = _remaining_tokens(request)
    detail = (
        f"{exc} Remaining tokens: {remaining if remaining is not None else 'unknown'}. "
        "Ask a tenant administrator to raise the AI budget."
    )
    return JSONResponse(
        status_code=429,
        content={
            "detail": detail,
            "code": "AI_BUDGET_EXCEEDED",
            "remaining_tokens": remaining,
        },
        headers={"Retry-After": str(exc.retry_after_seconds)},
    )


@app.exception_handler(LlmRateLimited)
async def _llm_rate_limited(_request: Request, exc: LlmRateLimited) -> JSONResponse:
    return JSONResponse(
        status_code=429,
        content={
            "detail": str(exc),
            "code": "AI_RATE_LIMITED",
        },
        headers={"Retry-After": str(exc.retry_after_seconds)},
    )


@app.exception_handler(LlmUnavailable)
async def _llm_unavailable(_request: Request, exc: LlmUnavailable) -> JSONResponse:
    return JSONResponse(
        status_code=503,
        content={
            "detail": str(exc),
            "code": "AI_UNAVAILABLE",
        },
        headers={"Retry-After": str(max(1, exc.retry_after_seconds))},
    )
