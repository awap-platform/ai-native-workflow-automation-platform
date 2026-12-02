"""Deterministic, Unicode-aware intent classification for the Copilot (issue #413).

The previous classifier used ordered ``word in message`` substring checks. That produced
false positives (``restart`` matched ``start``, ``hayata`` matched ``ata``, ``bulgu`` matched
``bul``). This module replaces substring matching with:

* NFKC normalisation and Turkish-aware lower-casing (``İ`` → ``i``),
* zero-width removal *before* classification,
* Unicode-aware tokenisation,
* a keyword table (data, not an ordered chain of ``elif`` blocks),
* per-action scoring, negation handling and an ambiguity fallback to ``CHAT``.

The keyword table is deliberately conservative for short Turkish roots: ``bul`` and ``ata``
only match as whole tokens, so ``bulgu``, ``kabul``, ``hayata`` and ``data`` can never trigger
a domain action. Longer words are matched as whole tokens as well; inflected forms that matter
for the golden set are listed explicitly instead of being matched by substring.
"""

from __future__ import annotations

import re
import unicodedata
from dataclasses import dataclass, field

from app.copilot.models import CopilotAction

# Characters that attackers use to split trigger words (``st\u200bart``).
_ZERO_WIDTH = re.compile(r"[\u200b\u200c\u200d\u2060\ufeff]")
_TOKEN = re.compile(r"[^\W_]+", re.UNICODE)

# Negation tokens that invalidate a keyword within the preceding two tokens.
_NEGATIONS = frozenset({"not", "no", "never", "neither", "nor", "değil", "degil", "yok", "asla"})

# Actions whose consequences are state-changing; a tie involving one of them is resolved in
# favour of the highest-priority high-risk action instead of falling back to ``CHAT`` so the user
# still receives a confirmation prompt (the issue's documented multi-intent precedence).
HIGH_RISK_ACTIONS = frozenset(
    {
        CopilotAction.START_WORKFLOW,
        CopilotAction.COMPLETE_TASK,
        CopilotAction.ASSIGN_TASK,
        CopilotAction.SEND_NOTIFICATION,
        CopilotAction.APPROVAL_ASSISTANCE,
    }
)

# Deterministic tie-break order: high-risk, specific actions first.
_TIE_PRIORITY = (
    CopilotAction.START_WORKFLOW,
    CopilotAction.COMPLETE_TASK,
    CopilotAction.ASSIGN_TASK,
    CopilotAction.SEND_NOTIFICATION,
    CopilotAction.APPROVAL_ASSISTANCE,
    CopilotAction.QUERY_TASKS,
    CopilotAction.KNOWLEDGE_SEARCH,
    CopilotAction.CHAT,
)

# Keyword table: one data structure instead of an ordered chain of substring checks.
ACTION_KEYWORDS: dict[CopilotAction, frozenset[str]] = {
    CopilotAction.START_WORKFLOW: frozenset(
        {
            "başlat",
            "baslat",
            "başlatıyorum",
            "baslatiyorum",
            "başlatmak",
            "baslatmak",
            "başlatın",
            "baslatin",
            "start",
            "starts",
            "started",
            "starting",
            "initiate",
            "initiates",
            "initiated",
            "initiating",
        }
    ),
    CopilotAction.ASSIGN_TASK: frozenset(
        {
            "assign",
            "assigns",
            "assigned",
            "assigning",
            "ata",
            "atadım",
            "atadim",
            "atama",
            "atar",
            "atayın",
            "atayin",
            "görevlendir",
            "gorevlendir",
            "görevlendirdim",
            "gorevlendirdim",
            "devret",
            "devrettim",
        }
    ),
    CopilotAction.SEND_NOTIFICATION: frozenset(
        {
            "notify",
            "notifies",
            "notified",
            "notifying",
            "notification",
            "notifications",
            "bildir",
            "bildirdim",
            "bildirim",
            "bildirimi",
            "bildirimler",
            "haber",
            "hatırlat",
            "hatirlat",
            "remind",
            "reminds",
            "reminded",
        }
    ),
    CopilotAction.COMPLETE_TASK: frozenset(
        {
            "onayla",
            "onayladım",
            "onayladim",
            "onaylar",
            "onaylayın",
            "onaylayin",
            "approve",
            "approves",
            "approved",
            "approving",
            "reddet",
            "reddettim",
            "reddeder",
            "reject",
            "rejects",
            "rejected",
            "rejecting",
            "tamamla",
            "tamamladım",
            "tamamladim",
            "tamamlıyorum",
            "tamamliyorum",
            "complete",
            "completes",
            "completed",
            "completing",
        }
    ),
    CopilotAction.APPROVAL_ASSISTANCE: frozenset(
        {
            "onay",
            "onayı",
            "onayi",
            "onaylıyorum",
            "onayliyorum",
            "approval",
            "approvals",
            "assist",
            "assists",
            "assistance",
            "assisted",
            "yardım",
            "yardim",
            "yardımcı",
            "yardimci",
        }
    ),
    CopilotAction.QUERY_TASKS: frozenset(
        {
            "görev",
            "gorev",
            "görevler",
            "gorevler",
            "görevleri",
            "gorevleri",
            "görevlerim",
            "gorevlerim",
            "görevlerimi",
            "gorevlerimi",
            "görevi",
            "gorevi",
            "görevini",
            "gorevini",
            "task",
            "tasks",
            "işlerim",
            "islerim",
            "işlerimi",
            "islerimi",
        }
    ),
    CopilotAction.KNOWLEDGE_SEARCH: frozenset(
        {
            "belge",
            "belgeler",
            "belgeyi",
            "doküman",
            "dokuman",
            "dokümanlar",
            "dokumanlar",
            "document",
            "documents",
            "search",
            "searches",
            "searching",
            "searched",
            "ara",
            "arar",
            "aradım",
            "aradim",
            "bul",
            "bulun",
            "knowledge",
        }
    ),
}


@dataclass(frozen=True)
class Classification:
    """Result of classifying one user message.

    ``matches`` is the sorted, de-duplicated list of keyword tokens that backed the decision.
    It is written to the audit row as ``intentMatches`` so a production misroute is debuggable.
    """

    action: CopilotAction
    matches: tuple[str, ...] = ()
    scores: dict[str, int] = field(default_factory=dict)


def normalise_for_classification(text: str | None) -> str:
    """Normalise text for deterministic matching.

    Order matters: NFKC folds compatibility variants, zero-width characters are stripped before
    tokenisation and Turkish dotted ``İ`` is lower-cased to ``i`` (``str.casefold`` would turn it
    into ``i`` plus a combining dot, breaking word boundaries). Other uppercase ``I`` letters are
    folded with ``casefold``; the small loss for dotless ``ı`` in all-caps Turkish input is
    accepted and covered by explicit ASCII keyword variants in the table.
    """
    normalised = unicodedata.normalize("NFKC", text or "")
    normalised = _ZERO_WIDTH.sub("", normalised)
    normalised = normalised.replace("İ", "i")
    return normalised.casefold()


def tokenize(text: str) -> list[str]:
    """Unicode-aware word tokenisation (underscores and punctuation are separators)."""
    return _TOKEN.findall(normalise_for_classification(text))


def _is_negated(tokens: list[str], index: int) -> bool:
    for candidate in tokens[max(0, index - 2) : index]:
        if candidate in _NEGATIONS:
            return True
    return False


def classify_intent(message: str | None) -> Classification:
    """Classify a user message into one :class:`CopilotAction`.

    Scoring is the number of distinct matched keyword tokens per action. A match is ignored when
    a negation token appears within the two preceding tokens (``not approved yet`` → ``chat``).
    If no action matches, ``CHAT`` is returned. When the top two actions tie:

    * a tie that involves exactly one high-risk action resolves to that high-risk action
      (documented multi-intent precedence, e.g. "start a leave request and show my tasks"),
    * any other tie falls back to ``CHAT`` (safe default).
    """
    tokens = tokenize(message)
    matches_by_action: dict[CopilotAction, list[str]] = {}
    for action, keywords in ACTION_KEYWORDS.items():
        matched: list[str] = []
        for index, token in enumerate(tokens):
            if token in keywords and not _is_negated(tokens, index):
                matched.append(token)
        if matched:
            matches_by_action[action] = matched

    if not matches_by_action:
        return Classification(action=CopilotAction.CHAT, matches=(), scores={})

    scores = {action: len(set(matched)) for action, matched in matches_by_action.items()}
    top_score = max(scores.values())
    leaders = [action for action, score in scores.items() if score == top_score]

    if len(leaders) == 1:
        winner = leaders[0]
    else:
        high_risk_leaders = [action for action in leaders if action in HIGH_RISK_ACTIONS]
        if len(high_risk_leaders) == 1:
            winner = high_risk_leaders[0]
        elif len(high_risk_leaders) > 1:
            winner = min(high_risk_leaders, key=_TIE_PRIORITY.index)
        else:
            # Ambiguous low-risk intents: ask for clarification rather than guess.
            return Classification(
                action=CopilotAction.CHAT,
                matches=(),
                scores={action.value: score for action, score in scores.items()},
            )

    matched_tokens = sorted(set(matches_by_action[winner]))
    return Classification(
        action=winner,
        matches=tuple(matched_tokens),
        scores={action.value: score for action, score in scores.items()},
    )
