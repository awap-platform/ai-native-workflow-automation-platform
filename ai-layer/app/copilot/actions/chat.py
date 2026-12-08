"""Copilot action handler group: chat (issue 434)."""

from __future__ import annotations

import time

from app.copilot.actions.spec import (
    AgentState,
)
from app.copilot.knowledge import (
    LOW_CONFIDENCE,
    NO_ANSWER,
    SEARCH_UNAVAILABLE,
    SUCCESS,
    assess_hits,
    summarize_hits,
    unavailable,
)
from app.copilot.llm_gateway import LlmUnavailable
from app.copilot.models import ToolCall
from app.copilot.prompts import PROMPT_VERSION


class ChatActions:
    async def _knowledge_search(self, state: AgentState) -> AgentState:
        call = await self.tools.invoke(
            "search_documents",
            {"query": state["message"], "limit": 10},
            state["security"],
        )
        # A failed call or a malformed payload is an outage, not evidence that nothing exists.
        if not call.ok or not isinstance(call.result, list):
            assessment = unavailable()
            self.metrics.increment(f"copilot.knowledge.{assessment.outcome.lower()}")
            return self._record(
                state,
                call,
                "Knowledge search is currently unavailable, so I cannot confirm whether a "
                "tenant document exists. Please retry, or ask a human to check the source.",
                data=None,
                confidence=0.0,
                outcome=SEARCH_UNAVAILABLE,
                requires_human_approval=True,
            )

        # The backend is tenant-scoped; this is a defensive check so a misbehaving adapter cannot
        # inject another tenant's document into the prompt or the summary.
        tenant_id = state["security"].tenant_id
        hits = [
            hit
            for hit in call.result
            if isinstance(hit, dict)
            and (not hit.get("tenantId") or str(hit.get("tenantId")) == tenant_id)
        ]
        summary = summarize_hits(hits, state["message"])
        state["retrieved"] = {
            "documentIds": summary.document_ids,
            "chunkRefs": summary.chunk_refs,
            "truncated": summary.truncated,
            "promptKey": "knowledge_search",
            "promptVersion": PROMPT_VERSION,
        }
        assessment = assess_hits(
            hits,
            state["message"],
            min_score=self.knowledge_min_score,
            min_hits=self.knowledge_min_hits,
            threshold=self.confidence_threshold,
        )
        self.metrics.increment(f"copilot.knowledge.{assessment.outcome.lower()}")
        state["citations"] = summary.sources

        if assessment.outcome == NO_ANSWER:
            answer = (
                "I don't know. I could not find a tenant document that answers this question, "
                "so I will not guess."
            )
            state["citations"] = []
            self._warn(
                state,
                "NO_ANSWER",
                "No tenant document matched the question; the Copilot did not guess.",
                "warning",
            )
            return self._record(
                state,
                call,
                answer,
                data=hits,
                confidence=assessment.confidence,
                outcome=NO_ANSWER,
                requires_human_approval=True,
            )
        if assessment.outcome == LOW_CONFIDENCE:
            titles = ", ".join(
                str(hit.get("title") or hit.get("fileId", "document"))
                for hit in hits[:3]
                if isinstance(hit, dict)
            )
            answer = (
                "I found possibly related tenant documents"
                + (f" ({titles})" if titles else "")
                + ", but their relevance score is below the confidence threshold. I cannot "
                "confirm this answer as a fact; please review the source or ask a human."
            )
            self._warn(
                state,
                "LOW_CONFIDENCE",
                "Retrieved sources were below the confidence threshold; human review is required.",
                "warning",
            )
            return self._record(
                state,
                call,
                answer,
                data=hits,
                confidence=assessment.confidence,
                outcome=LOW_CONFIDENCE,
                requires_human_approval=True,
            )

        return self._record(
            state,
            call,
            summary.answer,
            data=hits,
            confidence=assessment.confidence,
            outcome=SUCCESS,
            requires_human_approval=False,
        )

    async def _chat(self, state: AgentState) -> AgentState:
        user = await self.tools.invoke("get_user", {}, state["security"])
        state.setdefault("tool_calls", []).append(user.model_dump())
        route = state.get("route", {})
        provider_started = time.perf_counter()
        try:
            result = await self.llm_gateway.complete(
                state.get("prompt", ""),
                state["message"],
                route.get("model", "local-heuristic"),
                tenant_id=state["security"].tenant_id,
                prompt_hash=state.get("prompt_hash", ""),
            )
        except LlmUnavailable:
            self.metrics.increment("copilot.llm.unavailable")
            raise
        finally:
            self.metrics.observe(
                "copilot.provider.duration",
                (time.perf_counter() - provider_started) * 1_000,
                model=route.get("model", "local-heuristic"),
            )
        state["provider"] = result.provider
        state["fallback_reason"] = result.fallback_reason
        state["llm_usage"] = result.usage
        llm_call = ToolCall(
            name="llm",
            arguments={
                "provider": result.provider,
                "cached": result.cached,
                "fallbackReason": result.fallback_reason,
            },
            ok=True,
        )
        if result.text:
            return self._record(state, llm_call, result.text)
        name = ""
        if isinstance(user.result, dict):
            name = user.result.get("fullName") or user.result.get("email") or ""
        greeting = f"Hello {name}. " if name else ""
        return self._record(
            state,
            llm_call,
            greeting
            + "I can discover and start workflows, query and complete your tasks, assist with "
            "approvals and search tenant documents. What would you like to do?",
        )

    # ------------------------------------------------------------------ helpers
