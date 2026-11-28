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
