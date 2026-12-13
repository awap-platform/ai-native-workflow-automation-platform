"""LangGraph-backed Copilot agent.

LangGraph owns only the agent's internal planning state. Business workflow state remains exclusively
in the Java Workflow Engine; the agent can only request state changes through audited backend tools.
This boundary is what prevents the split-brain failure mode (C5).
"""

from __future__ import annotations

import json
import os
import time
from typing import Any

from app.config import cache_backend
from app.copilot.actions.handlers import ActionHandlers
from app.copilot.actions.registry import (
    CACHEABLE_ACTIONS,
    HIGH_RISK_ACTIONS,
    SPECS,
    bind_actions,
    validate,
)
from app.copilot.actions.spec import AgentState
from app.copilot.guardrails import (
    GuardrailViolation,
    sanitize_input,
)
from app.copilot.intent import classify_intent
from app.copilot.knowledge import (
    DEFAULT_MIN_HITS,
    DEFAULT_MIN_SCORE,
)
from app.copilot.llm_client import LlmClient
from app.copilot.llm_gateway import LlmGateway
from app.copilot.metrics import CopilotMetrics
from app.copilot.models import (
    Citation,
    CopilotAction,
    CopilotAudit,
    CopilotRequest,
    CopilotResponse,
    CopilotWarning,
    GuardrailSummary,
    SecurityContext,
    ToolCall,
)
from app.copilot.prompts import (
    PROMPT_VERSION,
    normalize_locale,
    prompt_for_action,
    prompt_hash,
    prompt_key_for_action,
)
from app.copilot.proposals import (
    ApprovalProposalStore,
)
from app.copilot.response_cache import ResponseCache
from app.copilot.routing import ModelRouter
from app.copilot.semantic_guardrails import SemanticGuardrailLayer
from app.copilot.shared_state import RedisResponseCache, build_shared_state
from app.copilot.tools import ToolRegistry

try:  # pragma: no cover - exercised only when the pinned dependency is installed
    from langgraph.graph import END, StateGraph

    LANGGRAPH_AVAILABLE = True
except Exception:  # pragma: no cover - deterministic fallback keeps the service usable
    END = "__end__"
    StateGraph = None  # type: ignore[assignment]
    LANGGRAPH_AVAILABLE = False


PROPOSAL_CONTEXT_KEYS = frozenset({"proposalId", "proposalHash"})


def _tool_context(context: dict[str, Any]) -> dict[str, Any]:
    """Drop the proposal binding the transport may have injected: it is request metadata only.

    Keeping it out of the tool context also keeps the preview and the confirmation hashing an
    identical payload, so a legitimate confirmation never fails on a transport-added field.
    """
    return {key: value for key, value in context.items() if key not in PROPOSAL_CONTEXT_KEYS}


def _context_text(context: dict[str, Any], key: str) -> str | None:
    value = context.get(key)
    return str(value) if value else None


class CopilotAgent(ActionHandlers):
    def __init__(
        self,
        tools: ToolRegistry | None = None,
        router: ModelRouter | None = None,
        llm: LlmClient | None = None,
        metrics: CopilotMetrics | None = None,
        confidence_threshold: float | None = None,
        knowledge_min_score: float | None = None,
        knowledge_min_hits: int | None = None,
        response_cache: ResponseCache | None = None,
        llm_gateway: LlmGateway | None = None,
        approval_proposals: ApprovalProposalStore | None = None,
        semantic_guardrails: SemanticGuardrailLayer | None = None,
    ) -> None:
        self.tools = tools or ToolRegistry()
        self.router = router or ModelRouter()
        self.llm = llm or LlmClient()
        self.metrics = metrics or CopilotMetrics()
        self.semantic_guardrails = semantic_guardrails or SemanticGuardrailLayer()
        self.approval_proposals = (
            approval_proposals
            if approval_proposals is not None
            else ApprovalProposalStore(
                ttl_seconds=float(os.getenv("AI_APPROVAL_PROPOSAL_TTL_SECONDS", "900")),
                max_entries=int(os.getenv("AI_APPROVAL_PROPOSAL_MAX_ENTRIES", "1000")),
            )
        )
        shared = build_shared_state()
        self.shared_state = shared
        self.llm_gateway = llm_gateway or LlmGateway(
            primary=self.llm,
            metrics=self.metrics,
            monthly_budget_tokens=int(os.getenv("AI_LLM_MONTHLY_BUDGET_TOKENS", "1000000")),
            per_minute_limit=int(os.getenv("AI_LLM_RATE_LIMIT_PER_MINUTE", "60")),
            cache_ttl_seconds=float(os.getenv("AI_LLM_CACHE_TTL_SECONDS", "30")),
            cache_max_entries=int(os.getenv("AI_LLM_CACHE_MAX_ENTRIES", "256")),
            cost_micros_per_token=int(os.getenv("AI_LLM_COST_MICROS_PER_TOKEN", "2")),
            max_output_tokens=int(os.getenv("AI_LLM_MAX_OUTPUT_TOKENS", "1024")),
            shared=shared,
        )
        response_cache_ttl = float(os.getenv("AI_RESPONSE_CACHE_TTL_SECONDS", "30"))
        if response_cache is not None:
            self.cache = response_cache
        elif shared is not None and cache_backend() == "redis":
            self.cache = RedisResponseCache(shared.state, response_cache_ttl)
        else:
            self.cache = ResponseCache(ttl_seconds=response_cache_ttl)
        self.confidence_threshold = (
            confidence_threshold
            if confidence_threshold is not None
            else float(os.getenv("AI_CONFIDENCE_THRESHOLD", "0.7"))
        )
        self.knowledge_min_score = (
            knowledge_min_score
            if knowledge_min_score is not None
            else float(os.getenv("AI_KNOWLEDGE_MIN_SCORE", str(DEFAULT_MIN_SCORE)))
        )
        self.knowledge_min_hits = (
            knowledge_min_hits
            if knowledge_min_hits is not None
            else int(os.getenv("AI_KNOWLEDGE_MIN_HITS", str(DEFAULT_MIN_HITS)))
        )
        # Startup self-check: every action has a handler, prompt and permission story.
        self.actions = bind_actions(self)
        validate(self.actions)
        self.graph = self._build_graph()

    # ------------------------------------------------------------------ graph
    def _build_graph(self):
        if not LANGGRAPH_AVAILABLE or StateGraph is None:
            return None
        graph = StateGraph(AgentState)
        graph.add_node("classify", self._classify)
        graph.add_node("plan", self._plan)
        graph.add_node("act", self._act)
        graph.add_node("finalize", self._finalize)
        graph.set_entry_point("classify")
        graph.add_edge("classify", "plan")
        graph.add_edge("plan", "act")
        graph.add_edge("act", "finalize")
        graph.add_edge("finalize", END)
        return graph.compile()

    async def run(self, request: CopilotRequest, security: SecurityContext) -> CopilotResponse:
        started = time.perf_counter()
        cache_key = self._cache_key(request, security)
        if cache_key is not None:
            cached = self.cache.get(cache_key)
            if cached is not None:
                self.metrics.increment("copilot.cache.hit")
                self.metrics.observe(
                    "copilot.request.duration",
                    (time.perf_counter() - started) * 1_000,
                    tier=cached.model_tier or "none",
                    action=cached.action.value,
                    outcome="CACHE_HIT",
                    cache_hit="true",
                )
                return cached.model_copy(
                    update={
                        "correlation_id": security.correlation_id,
                        "idempotency_key": request.idempotency_key,
                        "cache_hit": True,
                    }
                )
        state: AgentState = {
            "message": request.message,
            "context": _tool_context(request.context),
            "security": security,
            "idempotency_key": request.idempotency_key,
            "confirm_high_risk": request.confirm_high_risk,
            "proposal_id": request.proposal_id or _context_text(request.context, "proposalId"),
            "proposal_hash": request.proposal_hash
            or _context_text(request.context, "proposalHash"),
            "tool_calls": [],
            "warnings": [],
            "citations": [],
            "prompt_key": "chat",
            "prompt_hash": prompt_hash("chat"),
        }
        if request.action is not None:
            state["action"] = request.action

        if self.graph is not None:
            final = await self.graph.ainvoke(state)
        else:
            for step in (self._classify, self._plan, self._act, self._finalize):
                state = await step(state)  # type: ignore[assignment]
            final = state

        outcome = "HITL" if final.get("requires_human_approval") else "SUCCESS"
        self.metrics.observe(
            "copilot.request.duration",
            (time.perf_counter() - started) * 1_000,
            tier=final.get("route", {}).get("tier") or "none",
            action=final.get("action", CopilotAction.CHAT).value,
            outcome=outcome,
            cache_hit="false",
        )
        route = final.get("route", {})
        proposal = final.get("proposal") or {}
        retrieved = final.get("retrieved") or {}
        tool_calls = [ToolCall(**call) for call in final.get("tool_calls", [])]
        citations = [Citation(**citation) for citation in final.get("citations", [])]
        warnings = [CopilotWarning(**warning) for warning in final.get("warnings", [])]
        guardrail_fields = final.get("guardrail") or {}
        guardrail = GuardrailSummary(
            policy=guardrail_fields.get("guardrailPolicy"),
            decision=guardrail_fields.get("guardrailDecision") or "allow",
            score=float(guardrail_fields.get("guardrailScore") or 0.0),
            version=str(guardrail_fields.get("guardrailVersion") or ""),
            unavailable=bool(guardrail_fields.get("guardrailUnavailable") or False),
        )
        budget = self._budget_usage(security, route, final.get("llm_usage"))
        # The locale the prompts were actually loaded in (issue 543): the request value when it is
        # supported, otherwise the default. Recorded so the audit names the exact localized file.
        effective_locale, _ = normalize_locale(request.locale)
        derived_request_id = (
            f"{security.tenant_id}:{final.get('prompt_hash', '')}:"
            f"{final.get('action', CopilotAction.CHAT).value}"
        )
        request_id = request.idempotency_key or security.correlation_id or derived_request_id
        audit = CopilotAudit(
            request_id=request_id,
            action=final.get("action", CopilotAction.CHAT).value,
            intent_matches=list(final.get("intent_matches", [])),
            outcome=final.get("outcome"),
            confidence=final["confidence"],
            requires_human_approval=final.get("requires_human_approval", False),
            tool_calls=tool_calls,
            idempotency_key=request.idempotency_key,
            correlation_id=security.correlation_id,
            prompt_key=final.get("prompt_key", "chat"),
            prompt_version=PROMPT_VERSION,
            prompt_hash=final.get("prompt_hash", prompt_hash("chat")),
            locale=effective_locale,
            model=route.get("model"),
            model_tier=route.get("tier"),
            routing_reason=route.get("routingReason"),
            proposal_id=proposal.get("proposalId"),
            proposal_hash=proposal.get("proposalHash"),
            decision=proposal.get("decision"),
            retrieved_document_ids=retrieved.get("documentIds") or [],
        )
        response = CopilotResponse(
            answer=final["answer"],
            action=final["action"],
            confidence=final["confidence"],
            requires_human_approval=final.get("requires_human_approval", False),
            tool_calls=tool_calls,
            data=final.get("data"),
            model=route.get("model"),
            model_tier=route.get("tier"),
            routing_reason=route.get("routingReason"),
            routing_policy=route.get("routingPolicy"),
            estimated_cost_micros=route.get("estimatedCostMicros"),
            prompt_key=final.get("prompt_key", "chat"),
            prompt_version=PROMPT_VERSION,
            prompt_hash=final.get("prompt_hash", prompt_hash("chat")),
            locale=effective_locale,
            correlation_id=security.correlation_id,
            idempotency_key=request.idempotency_key,
            provider=final.get("provider"),
            fallback_reason=final.get("fallback_reason"),
            outcome=final.get("outcome"),
            citations=citations,
            budget=budget,
            warnings=warnings,
            guardrail=guardrail,
            audit=audit,
        )
        if cache_key is not None:
            self.metrics.increment("copilot.cache.miss")
            self.cache.put(cache_key, response)
        return response

    def _cache_key(self, request: CopilotRequest, security: SecurityContext) -> str | None:
        """Only explicit read-only chat requests are cacheable.

        State-changing requests, high-risk confirmations, request-scoped context and idempotent
        submissions must always execute so the cache can never change an outcome.
        """
        if not self.cache.enabled or request.action not in CACHEABLE_ACTIONS:
            return None
        if request.context or request.confirm_high_risk or request.idempotency_key:
            return None
        prompt_key = prompt_key_for_action(request.action.value)
        return (
            f"{security.tenant_id}:{security.user_id}:{prompt_key}:"
            f"{prompt_hash(prompt_key)}:{request.message}"
        )

    # ------------------------------------------------------------------ nodes
    async def _classify(self, state: AgentState) -> AgentState:
        if state.get("action"):
            # An explicit action is authoritative; no keyword scoring runs.
            state.setdefault("intent_matches", [])
            return state
        # Classification never reads ``state["context"]``: document/context text must not be able
        # to drive the chosen action (prompt-driven intent hijack defence).
        result = classify_intent(state["message"])
        state["action"] = result.action
        state["intent_matches"] = list(result.matches)
        self.metrics.increment(f"copilot.intent.{result.action.value}")
        return state

    async def _plan(self, state: AgentState) -> AgentState:
        action = state.get("action", CopilotAction.CHAT)
        high_risk = action in HIGH_RISK_ACTIONS
        report = self.semantic_guardrails.screen_input(state["message"], action.value, high_risk)
        state["guardrail"] = report.audit_fields()
        self.metrics.increment(f"copilot.guardrail.classifier.{report.classifier}")
        if report.unavailable:
            self._warn(
                state,
                "GUARDRAIL_UNAVAILABLE",
                "The semantic guardrail classifier was unavailable. High-risk actions fail closed.",
                "warning",
            )
        if report.blocked:
            top = report.top
            state["answer"] = (
                "I cannot process this request because it violates the configured safety policy "
                "(prompt-injection or guardrail block). No tool was called."
            )
            state["confidence"] = 0.0
            state["requires_human_approval"] = False
            state["outcome"] = "GUARDRAIL_BLOCKED"
            state["data"] = {
                "errorCode": "GUARDRAIL_BLOCKED",
                "policy": top.policy.value if top else None,
            }
            self._warn(
                state,
                f"GUARDRAIL_{top.policy.value.upper()}_BLOCKED" if top else "GUARDRAIL_BLOCKED",
                "The request was blocked by the safety policy and no tool was called.",
                "error",
            )
            self.metrics.increment("copilot.guardrail.semantic_input_blocked")
            return state
        if report.redacted and report.redacted_text is not None:
            state["message"] = report.redacted_text
            self._warn(
                state,
                "PII_REDACTED",
                "Personal data in the request was redacted before it reached the model.",
                "warning",
            )
            self.metrics.increment("copilot.guardrail.semantic_input_redacted")
        try:
            sanitized = sanitize_input(state["message"])
            state["message"] = sanitized.text
            if sanitized.sanitized:
                self._warn(
                    state,
                    "INPUT_NORMALIZED",
                    "Zero-width characters or extra whitespace were removed from the request.",
                    "info",
                )
                self.metrics.increment("copilot.guardrail.input_sanitized")
        except GuardrailViolation as ex:
            state["answer"] = str(ex)
            state["confidence"] = 0.0
            state["requires_human_approval"] = False
            state["action"] = state.get("action", CopilotAction.CHAT)
            state["outcome"] = "GUARDRAIL_BLOCKED"
            self._warn(state, "INPUT_BLOCKED", str(ex), "error")
            self.metrics.increment("copilot.guardrail.input_blocked")
            return state

        action = state.get("action", CopilotAction.CHAT)
        security = state["security"]
        decision = self.router.route(
            state["message"],
            action,
            latency_budget_ms=(
                security.latency_budget_ms if security.latency_budget_ms is not None else 10_000
            ),
            remaining_budget_tokens=security.remaining_budget_tokens,
            risk=security.task_risk,
        )
        state["route"] = {
            "tier": decision.tier.value,
            "model": decision.model,
            "complexity": decision.complexity,
            "reason": decision.reason,
            **decision.as_audit(),
        }
        prompt_key = prompt_key_for_action(action.value)
        state["prompt_key"] = prompt_key
        state["prompt_hash"] = prompt_hash(prompt_key)
        state["prompt"] = prompt_for_action(action.value)
        self.metrics.increment(f"copilot.route.{decision.tier.value}")
        return state

    async def _act(self, state: AgentState) -> AgentState:
        if state.get("answer"):
            return state
        action = state.get("action", CopilotAction.CHAT)
        high_risk = action in HIGH_RISK_ACTIONS
        tool_report = self.semantic_guardrails.screen_tool_intent(
            state["message"], action.value, high_risk
        )
        state["guardrail"] = tool_report.audit_fields()
        if tool_report.blocked:
            top = tool_report.top
            state["answer"] = (
                "I cannot perform that tool action because it violates the tool-use policy. "
                "No domain tool was called."
            )
            state["confidence"] = 0.0
            state["requires_human_approval"] = False
            state["outcome"] = "GUARDRAIL_TOOL_BLOCKED"
            state["data"] = {
                "errorCode": "GUARDRAIL_TOOL_BLOCKED",
                "policy": top.policy.value if top else None,
            }
            self._warn(
                state,
                "TOOL_USE_BLOCKED",
                "The requested tool action violated the tool-use policy; "
                "no domain tool was called.",
                "error",
            )
            self.metrics.increment("copilot.guardrail.semantic_tool_blocked")
            return state
        try:
            # One dispatch point: the registry owns handler, risk, cacheability and prompt.
            spec = self.actions.get(action) or self.actions[CopilotAction.CHAT]
            return await spec.handler(state)
        except GuardrailViolation as ex:
            state["answer"] = str(ex)
            state["confidence"] = 0.0
            state["requires_human_approval"] = False
            state["outcome"] = "GUARDRAIL_BLOCKED"
            self._warn(state, "ACTION_BLOCKED", str(ex), "error")
            self.metrics.increment("copilot.guardrail.action_blocked")
            return state

    # Instance registry: one source of truth for dispatch, risk, caching and prompt keys.
    def _registry(self):
        return bind_actions(self)


ACTIONS = SPECS


def build_default_agent() -> CopilotAgent:
    return CopilotAgent()


def format_tool_payload(payload: Any) -> str:
    """Stable JSON rendering used in structured logs."""
    return json.dumps(payload, default=str, sort_keys=True)
