# Build stage (monorepo context: the repository root is the build context)
FROM node:26-alpine AS base
# Node 25 and later no longer ship Corepack, so the pinned package manager is installed directly
# instead of enabled through corepack. Keep the version in step with "packageManager".
ARG PNPM_VERSION=12.30.1
RUN npm install --global pnpm@${PNPM_VERSION} && pnpm --version

FROM base AS deps
WORKDIR /app
COPY frontend/package.json frontend/pnpm-lock.yaml frontend/pnpm-workspace.yaml ./
RUN pnpm install --frozen-lockfile

FROM base AS builder
WORKDIR /app
COPY --from=deps /app/node_modules ./node_modules
COPY frontend/ ./
# Issue 623: rewrites are serialized at build time; the SSO auth proxy must target the Compose
# backend service from inside the frontend container.
ENV API_PROXY_TARGET=http://backend:8080
RUN pnpm build

# Runtime stage. Issue #407: non-root UID 10001; telemetry off; the cache directory is writable in
# case the orchestrator does not mount an emptyDir over it.
FROM node:26-alpine AS runner
WORKDIR /app
ENV NODE_ENV=production \
    NEXT_TELEMETRY_DISABLED=1 \
    API_PROXY_TARGET=http://backend:8080
RUN addgroup -S -g 10001 app && adduser -S -u 10001 -G app app
COPY --from=builder --chown=app:app /app/.next ./.next
# `next start` serves public assets from ./public at runtime. The AWAP brand logo lives here.
COPY --from=builder --chown=app:app /app/public ./public
COPY --from=builder --chown=app:app /app/node_modules ./node_modules
COPY --from=builder --chown=app:app /app/package.json ./package.json
# The runtime reads Cache Components / per-request rendering settings from the
# Next config. Without it, nonce-aware dynamic routes fail with DYNAMIC_SERVER_USAGE.
COPY --from=builder --chown=app:app /app/next.config.ts ./next.config.ts
RUN mkdir -p /app/.next/cache && chown -R app:app /app/.next/cache
USER 10001
EXPOSE 3000
HEALTHCHECK --interval=10s --timeout=5s --start-period=20s --retries=3 \
  CMD node -e "fetch('http://127.0.0.1:3000/api/health/ready').then((r) => process.exit(r.ok ? 0 : 1)).catch(() => process.exit(1))"
CMD ["node", "node_modules/next/dist/bin/next", "start", "-p", "3000"]
