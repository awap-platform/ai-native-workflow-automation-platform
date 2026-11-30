"""Runtime metadata and dependency configuration for the AI layer."""

from __future__ import annotations

import os
import platform
from importlib.metadata import PackageNotFoundError, version

SERVICE_NAME = "ai-layer"


def package_version() -> str:
    """Return the installed package version, falling back to the pyproject version."""
    try:
        return version("awap-ai-layer")
    except PackageNotFoundError:
        return "0.1.0"


SERVICE_VERSION = os.getenv("AI_LAYER_VERSION", package_version())
BUILD_SHA = os.getenv("AI_LAYER_BUILD_SHA", "local")
PYTHON_VERSION = platform.python_version()

# Readiness is dependency-driven. The current layer has no mandatory runtime
# dependency, so readiness is healthy unless a dependency URL is configured.
DEPENDENCY_URL = os.getenv("AI_LAYER_DEPENDENCY_URL", "").strip() or None
DEPENDENCY_TIMEOUT_SECONDS = float(os.getenv("AI_LAYER_DEPENDENCY_TIMEOUT_SECONDS", "2.0"))


def service_token() -> str:
    """Return the configured service credential, read at call time so tests can override it."""
    return os.getenv("AI_LAYER_SERVICE_TOKEN", "").strip()


def allow_unauthenticated() -> bool:
    """Explicit test/dev escape hatch; a production deployment must never set this."""
    return os.getenv("AI_ALLOW_UNAUTHENTICATED", "").strip().lower() == "true"


def validate_security_configuration() -> None:
    """Fail closed at startup when the service credential is missing (issue #401)."""
    if not service_token() and not allow_unauthenticated():
        raise RuntimeError("AI_LAYER_SERVICE_TOKEN is required")


def environment() -> str:
    """Deployment environment; staging/prod must share state across replicas (issue #408)."""
    return os.getenv("ENVIRONMENT", "dev").strip().lower() or "dev"


def redis_url() -> str | None:
    return os.getenv("REDIS_URL", "").strip() or None


def _backend(variable: str) -> str:
    configured = os.getenv(variable, "").strip().lower()
    if configured:
        return configured
    return "redis" if redis_url() else "memory"


def usage_backend() -> str:
    return _backend("AI_USAGE_STORE")


def cache_backend() -> str:
    return _backend("AI_CACHE_BACKEND")


def job_backend() -> str:
    return _backend("AI_JOB_STORE")


def validate_state_configuration() -> None:
    """Refuse a per-replica state backend in staging/prod (issue #408)."""
    selected = {
        "AI_USAGE_STORE": usage_backend(),
        "AI_CACHE_BACKEND": cache_backend(),
        "AI_JOB_STORE": job_backend(),
    }
    invalid = {name: value for name, value in selected.items() if value not in {"redis", "memory"}}
    if invalid:
        raise RuntimeError(f"Unknown shared-state backend selection: {invalid}")
    if environment() in {"prod", "production", "staging"}:
        memory = {name: value for name, value in selected.items() if value == "memory"}
        if memory:
            raise RuntimeError(
                f"{memory} must select redis in {environment()}: per-replica budgets, caches "
                "and jobs are unsafe behind a load balancer."
            )
    if any(value == "redis" for value in selected.values()) and not redis_url():
        raise RuntimeError("REDIS_URL is required when a shared-state backend selects redis.")
