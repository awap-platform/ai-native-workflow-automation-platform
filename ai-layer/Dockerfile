# Build stage: resolve and install dependencies with uv.
# zstandard and PyYAML have no cp315 wheels yet, so they must be compiled from source. The full
# python image already ships build-essential, which keeps the build independent of the Ubuntu
# archive (a runner-side apt DNS outage used to block every Compose build).
FROM python:3.15 AS builder
WORKDIR /app
COPY ai-layer/pyproject.toml ai-layer/uv.lock ./
RUN pip install --no-cache-dir uv && uv sync --locked --no-dev

# Runtime stage. Issue #407: non-root UID 10001, no bytecode writes (read-only rootfs friendly),
# and an image healthcheck against the readiness endpoint.
FROM python:3.15-slim
RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --create-home --home-dir /app app
COPY --from=builder --chown=app:app /app/.venv /app/.venv
COPY --chown=app:app ai-layer/app /app/app
# Issue #291: committed protobuf/gRPC stubs imported as `ai.v1`.
COPY --chown=app:app ai-layer/ai /app/ai
WORKDIR /app
ENV PATH=/app/.venv/bin:$PATH \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1
USER 10001
EXPOSE 8000
HEALTHCHECK --interval=10s --timeout=5s --start-period=20s --retries=3 \
  CMD python -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8000/api/v1/health/ready', timeout=3).status == 200 else 1)"
# Workers default to 1: the actor nonce/rate-limit stores are in-process until #408 moves them to
# Redis, so more than one worker would weaken single-use enforcement. The proxy allowance defaults
# to loopback (never "*"); operators set FORWARDED_ALLOW_IPS to the ingress/proxy CIDR.
CMD ["sh", "-c", "exec uvicorn app.main:app --host 0.0.0.0 --port 8000 --workers ${UVICORN_WORKERS:-1} --proxy-headers --forwarded-allow-ips \"${FORWARDED_ALLOW_IPS:-127.0.0.1}\""]
