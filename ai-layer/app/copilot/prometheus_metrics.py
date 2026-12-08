"""Process-wide Prometheus metrics for the Copilot (issue #408).

The JSON ``/api/v1/copilot/metrics`` endpoint stays as a per-replica projection for debugging. These
counters/histograms are the multi-replica source of truth: they are aggregated by Prometheus, so a
per-replica reservoir of percentile samples is no longer the only latency signal.
"""

from __future__ import annotations

from prometheus_client import Counter, Histogram

LLM_CALLS = Counter(
    "awap_ai_llm_calls_total",
    "LLM provider calls made by the AI layer, by outcome.",
    ["outcome"],
)
LLM_TOKENS = Counter(
    "awap_ai_llm_tokens_total",
    "Prompt plus completion tokens recorded by the LLM gateway.",
)
LLM_COST = Counter(
    "awap_ai_llm_cost_micros_total",
    "Estimated LLM cost in micro-units.",
)
CACHE_HITS = Counter(
    "awap_ai_llm_cache_hits_total",
    "Prompt/response cache hits served without a provider call.",
)
RATE_LIMITED = Counter(
    "awap_ai_llm_rate_limited_total",
    "Requests rejected by the per-tenant rate limit.",
)
BUDGET_EXCEEDED = Counter(
    "awap_ai_llm_budget_exceeded_total",
    "Requests rejected because the monthly token budget is exhausted.",
)
STORE_UNAVAILABLE = Counter(
    "awap_ai_llm_store_unavailable_total",
    "LLM calls failed closed because the shared state store was unavailable.",
)
PROMPT_LOCALE_FALLBACK = Counter(
    "awap_ai_prompt_locale_fallback_total",
    "Prompt loads that fell back to English because the requested locale was"
    " blank, unknown or missing.",
    ["reason"],
)
OBSERVATIONS = Histogram(
    "awap_ai_copilot_observation_seconds",
    "Copilot observations (latency, queue wait) in seconds, by metric name.",
    ["metric"],
)


def record_increment(name: str, amount: int = 1) -> None:
    """Map the CopilotMetrics names to Prometheus counters."""
    if name == "copilot.llm.calls":
        LLM_CALLS.labels(outcome="ok").inc(amount)
    elif name == "copilot.llm.failures":
        LLM_CALLS.labels(outcome="error").inc(amount)
    elif name == "copilot.llm.tokens":
        LLM_TOKENS.inc(amount)
    elif name == "copilot.llm.cost.micros":
        LLM_COST.inc(amount)
    elif name == "copilot.llm.cache.hit":
        CACHE_HITS.inc(amount)
    elif name == "copilot.llm.rate.rejected":
        RATE_LIMITED.inc(amount)
    elif name == "copilot.llm.budget.rejected":
        BUDGET_EXCEEDED.inc(amount)
    elif name == "copilot.llm.store.unavailable":
        STORE_UNAVAILABLE.inc(amount)


def record_observation(name: str, value_ms: float) -> None:
    OBSERVATIONS.labels(metric=name).observe(max(0.0, float(value_ms)) / 1_000.0)
