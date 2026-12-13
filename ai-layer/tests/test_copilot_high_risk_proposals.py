"""Preview-then-confirm conformance tests for high-risk Copilot actions (issue 536).

The security property is simple to state and easy to lose: a high-risk action executes only when
the caller presents the server-issued proposal whose hash still matches the exact payload the tool
will receive. These tests attack that property from every direction a client can reach — the flag
alone, a missing or foreign proposal, an edited payload, an expired proposal, a double confirm and
a restarted process — and count tool invocations rather than trusting the answer text.
"""

from __future__ import annotations

import asyncio
from typing import Any

from app.copilot.agent import CopilotAgent, LlmClient
from app.copilot.models import CopilotAction, CopilotRequest, CopilotResponse, SecurityContext
from app.copilot.proposals import ApprovalProposalStore
from app.copilot.tools import ToolRegistry


class RecordingClient:
    """Records every tool invocation so the tests can count executions."""

    def __init__(self, fail_tools: set[str] | None = None) -> None:
        self.calls: list[tuple[str, dict[str, Any], str | None]] = []
        self.fail_tools = fail_tools or set()

    async def call(self, name, payload, security, idempotency_key=None):  # type: ignore[no-untyped-def]
        self.calls.append((name, payload, idempotency_key))
        if name in self.fail_tools:
            raise RuntimeError(f"{name} failed")
        if name == "find_workflow":
            return [{"id": "wf-1", "name": "Leave Request"}]
        if name == "find_user":
            return [{"id": "user-2", "fullName": "Ada Lovelace", "email": "ada@example.com"}]
        if name == "create_workflow_instance":
            return {"id": "instance-1", "state": "STARTED"}
        if name == "complete_task":
            return {"id": payload["taskId"], "status": "COMPLETED"}
        if name == "assign_task":
            return {"id": payload["taskId"], "assigneeId": payload["assigneeId"]}
        if name == "create_approval":
            return {"id": "approval-1", "status": "OPEN"}
        return {"id": "notification-1", "status": "QUEUED"}

    def executions(self, tool: str) -> list[dict[str, Any]]:
        return [payload for name, payload, _ in self.calls if name == tool]

    def keys(self, tool: str) -> list[str | None]:
        return [key for name, _, key in self.calls if name == tool]

    def audits(self) -> list[dict[str, Any]]:
        return [payload for name, payload, _ in self.calls if name == "audit_decision"]


class Clock:
    def __init__(self) -> None:
        self.now = 1_000.0

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


def security(tenant: str = "tenant-a", user: str = "user-a") -> SecurityContext:
    return SecurityContext(
        tenant_id=tenant,
        user_id=user,
        role="TENANT_ADMIN",
        correlation_id="corr-proposal",
    )


def agent(
    client: RecordingClient,
    clock: Clock | None = None,
    ttl_seconds: float = 900.0,
) -> CopilotAgent:
    return CopilotAgent(
        tools=ToolRegistry(client),  # type: ignore[arg-type]
        llm=LlmClient(base_url="", api_key=""),
        confidence_threshold=0.7,
        approval_proposals=ApprovalProposalStore(ttl_seconds=ttl_seconds, now=clock or Clock()),
    )


def start_workflow(context: dict[str, Any] | None = None, key: str | None = "start-key"):
    return CopilotRequest(
        message="start the leave workflow",
        action=CopilotAction.START_WORKFLOW,
        context={"workflowId": "wf-1", **(context or {})},
        idempotency_key=key,
    )


def complete_task(comment: str | None = "Looks correct", key: str | None = "task-key"):
    return CopilotRequest(
        message="approve the task",
        action=CopilotAction.COMPLETE_TASK,
        context={"taskId": "task-1", "decision": "approve", "comment": comment},
        idempotency_key=key,
    )


def assign_task(assignee: str = "assignee-1", key: str | None = "assign-key"):
    return CopilotRequest(
        message="assign the task",
        action=CopilotAction.ASSIGN_TASK,
        context={"taskId": "task-1", "assigneeId": assignee},
        idempotency_key=key,
    )


def send_notification(recipient: str = "ada@example.com", key: str | None = "notify-key"):
    return CopilotRequest(
        message="notify the assignee",
        action=CopilotAction.SEND_NOTIFICATION,
        context={
            "recipient": recipient,
            "channel": "EMAIL",
            "templateKey": "task-assigned",
            "locale": "tr",
        },
        idempotency_key=key,
    )


def preview(
    copilot: CopilotAgent,
    request: CopilotRequest,
    caller: SecurityContext | None = None,
) -> CopilotResponse:
    """Ask for the preview; the request must not execute anything."""
    return asyncio.run(
        copilot.run(
            request.model_copy(update={"confirm_high_risk": False}),
            caller or security(),
        )
    )


def confirm(
    copilot: CopilotAgent,
    request: CopilotRequest,
    preview_response: CopilotResponse,
    *,
    caller: SecurityContext | None = None,
    proposal_id: str | None = None,
    proposal_hash: str | None = None,
    confirm_high_risk: bool = True,
) -> CopilotResponse:
    """Confirm a previewed request, echoing the issued proposal unless the test overrides it."""
    data = preview_response.data if isinstance(preview_response.data, dict) else {}
    return asyncio.run(
        copilot.run(
            request.model_copy(
                update={
                    "confirm_high_risk": confirm_high_risk,
                    "proposal_id": data.get("proposalId") if proposal_id is None else proposal_id,
                    "proposal_hash": (
                        data.get("proposalHash") if proposal_hash is None else proposal_hash
                    ),
                }
            ),
            caller or security(),
        )
    )


# ------------------------------------------------------------------ positive paths


def test_start_workflow_preview_then_confirm_creates_exactly_one_instance() -> None:
    client = RecordingClient()
    copilot = agent(client)

    first = preview(copilot, start_workflow())
    assert client.executions("create_workflow_instance") == []
    assert first.requires_human_approval is True
    assert first.data["proposedAction"] == "start_workflow"
    assert len(first.data["proposalHash"]) == 64
    assert first.data["expiresAt"] > 0

    second = confirm(copilot, start_workflow(), first)

    assert len(client.executions("create_workflow_instance")) == 1
    assert second.requires_human_approval is False
    assert second.data["id"] == "instance-1"
    assert second.outcome == "CONFIRMED"


def test_complete_task_proposal_is_bound_to_decision_and_comment() -> None:
    client = RecordingClient()
    copilot = agent(client)

    first = preview(copilot, complete_task())
    assert client.executions("complete_task") == []

    edited = confirm(copilot, complete_task(comment="Approved, ship it"), first)
    assert client.executions("complete_task") == []
    assert edited.data["errorCode"] == "PROPOSAL_PAYLOAD_MISMATCH"

    matching = confirm(copilot, complete_task(), first)
    assert len(client.executions("complete_task")) == 1
    assert matching.data["status"] == "COMPLETED"
    assert client.executions("complete_task")[0]["comment"] == "Looks correct"


def test_assign_task_requires_a_matching_proposal() -> None:
    client = RecordingClient()
    copilot = agent(client)

    first = preview(copilot, assign_task())
    assert client.executions("assign_task") == []

    tampered = confirm(copilot, assign_task(assignee="user-3"), first)
    assert client.executions("assign_task") == []
    assert tampered.data["errorCode"] == "PROPOSAL_PAYLOAD_MISMATCH"

    response = confirm(copilot, assign_task(), first)
    assert len(client.executions("assign_task")) == 1
    assert response.data["assigneeId"] == "assignee-1"


def test_send_notification_requires_a_matching_proposal() -> None:
    client = RecordingClient()
    copilot = agent(client)

    first = preview(copilot, send_notification())
    assert client.executions("send_notification") == []

    tampered = confirm(copilot, send_notification(recipient="everyone@example.com"), first)
    assert client.executions("send_notification") == []
    assert tampered.data["errorCode"] == "PROPOSAL_PAYLOAD_MISMATCH"

    response = confirm(copilot, send_notification(), first)
    assert len(client.executions("send_notification")) == 1
    assert response.data["status"] == "QUEUED"


def test_confirmed_proposal_replay_is_idempotent() -> None:
    client = RecordingClient()
    copilot = agent(client)
    first = preview(copilot, start_workflow())

    confirmed = confirm(copilot, start_workflow(), first)
    replay = confirm(copilot, start_workflow(), first)

    assert len(client.executions("create_workflow_instance")) == 1
    assert replay.data == confirmed.data
    assert "already confirmed" in replay.answer.lower()
    assert replay.outcome == "CONFIRMED"


def test_every_execution_is_audited_with_the_proposal_hash() -> None:
    client = RecordingClient()
    copilot = agent(client, clock=Clock())
    first = preview(copilot, start_workflow(key=None))
    confirm(copilot, start_workflow(key=None), first)

    proposed, confirmed = client.audits()[0], client.audits()[1]
    assert proposed["decision"] == "PROPOSED"
    assert proposed["proposalId"] == first.data["proposalId"]
    assert proposed["proposalHash"] == first.data["proposalHash"]
    assert proposed["proposalExpiresAt"] == first.data["expiresAt"]
    assert proposed["proposalAction"] == "start_workflow"
    assert confirmed["decision"] == "CONFIRMED"
    assert confirmed["proposalId"] == first.data["proposalId"]
    assert confirmed["proposalHash"] == first.data["proposalHash"]


# ------------------------------------------------------------ negative paths / unhappy


def test_a_confirmation_flag_alone_never_executes() -> None:
    client = RecordingClient()
    copilot = agent(client)

    response = asyncio.run(
        copilot.run(start_workflow().model_copy(update={"confirm_high_risk": True}), security())
    )

    assert client.executions("create_workflow_instance") == []
    assert response.data["errorCode"] == "PROPOSAL_REQUIRED"
    assert response.requires_human_approval is True


def test_missing_proposal_hash_is_rejected() -> None:
    client = RecordingClient()
    copilot = agent(client)
    first = preview(copilot, complete_task())

    response = confirm(
        copilot, complete_task(), first, proposal_hash="", proposal_id=first.data["proposalId"]
    )

    assert client.executions("complete_task") == []
    assert response.data["errorCode"] == "PROPOSAL_REQUIRED"


def test_unknown_proposal_id_is_rejected() -> None:
    client = RecordingClient()
    copilot = agent(client)
    first = preview(copilot, assign_task())

    response = confirm(copilot, assign_task(), first, proposal_id="0" * 32)

    assert client.executions("assign_task") == []
    assert response.data["errorCode"] == "PROPOSAL_UNKNOWN_OR_EXPIRED"


def test_wrong_hash_is_rejected() -> None:
    client = RecordingClient()
    copilot = agent(client)
    first = preview(copilot, start_workflow())

    response = confirm(copilot, start_workflow(), first, proposal_hash="f" * 64)

    assert client.executions("create_workflow_instance") == []
    assert response.data["errorCode"] == "PROPOSAL_PAYLOAD_MISMATCH"


def test_expired_proposal_is_rejected() -> None:
    client = RecordingClient()
    clock = Clock()
    copilot = agent(client, clock=clock, ttl_seconds=30)
    first = preview(copilot, send_notification())
    clock.advance(31)

    response = confirm(copilot, send_notification(), first)

    assert client.executions("send_notification") == []
    assert response.data["errorCode"] == "PROPOSAL_UNKNOWN_OR_EXPIRED"


def test_foreign_tenant_and_foreign_user_cannot_confirm() -> None:
    client = RecordingClient()
    copilot = agent(client)
    first = preview(copilot, start_workflow())

    other_tenant = confirm(
        copilot, start_workflow(), first, caller=security(tenant="tenant-b", user="user-a")
    )
    other_user = confirm(copilot, start_workflow(), first, caller=security(user="user-b"))

    assert client.executions("create_workflow_instance") == []
    assert other_tenant.data["errorCode"] == "PROPOSAL_UNKNOWN_OR_EXPIRED"
    assert other_user.data["errorCode"] == "PROPOSAL_UNKNOWN_OR_EXPIRED"


def test_a_proposal_cannot_authorise_a_different_action() -> None:
    client = RecordingClient()
    copilot = agent(client)
    first = preview(copilot, start_workflow())

    # Same proposal id/hash presented to a different high-risk action: the bound action differs,
    # so the payload hash can never match and the tool must not run.
    response = confirm(copilot, complete_task(), first, proposal_hash=first.data["proposalHash"])

    assert client.executions("complete_task") == []
    assert response.data["errorCode"] in {"PROPOSAL_ACTION_MISMATCH", "PROPOSAL_PAYLOAD_MISMATCH"}


def test_confirm_false_with_a_valid_proposal_does_not_execute() -> None:
    client = RecordingClient()
    copilot = agent(client)
    first = preview(copilot, start_workflow())

    response = confirm(copilot, start_workflow(), first, confirm_high_risk=False)

    assert client.executions("create_workflow_instance") == []
    # The caller gets a fresh preview instead: confirmation is an explicit act, not a side effect
    # of presenting a proposal.
    assert response.data["proposalId"] != first.data["proposalId"]
    assert response.requires_human_approval is True


def test_concurrent_double_confirm_executes_once() -> None:
    client = RecordingClient()
    copilot = agent(client)
    first = preview(copilot, start_workflow())
    bound = start_workflow().model_copy(
        update={
            "confirm_high_risk": True,
            "proposal_id": first.data["proposalId"],
            "proposal_hash": first.data["proposalHash"],
        }
    )

    async def race():  # type: ignore[no-untyped-def]
        return await asyncio.gather(copilot.run(bound, security()), copilot.run(bound, security()))

    first_response, second_response = asyncio.run(race())

    assert len(client.executions("create_workflow_instance")) == 1
    outcomes = {first_response.outcome, second_response.outcome}
    assert outcomes <= {"CONFIRMED", "PROPOSAL_IN_PROGRESS"}


def test_a_restart_between_preview_and_confirm_fails_closed() -> None:
    client = RecordingClient()
    first = preview(agent(client), start_workflow())

    # A new process has no memory of the proposal: confirming it must fail closed, never execute.
    restarted = agent(client)
    response = confirm(restarted, start_workflow(), first)

    assert client.executions("create_workflow_instance") == []
    assert response.data["errorCode"] == "PROPOSAL_UNKNOWN_OR_EXPIRED"


def test_a_failed_execution_releases_the_proposal_without_a_second_audit() -> None:
    client = RecordingClient(fail_tools={"create_workflow_instance"})
    copilot = agent(client)
    first = preview(copilot, start_workflow())

    failed = confirm(copilot, start_workflow(), first)
    assert len(client.executions("create_workflow_instance")) == 1
    assert failed.requires_human_approval is True
    assert failed.outcome == "CONFIRM_FAILED"
    audits_after_failure = len(client.audits())

    retried = confirm(copilot, start_workflow(), first)
    assert len(client.executions("create_workflow_instance")) == 2
    assert len(client.audits()) == audits_after_failure + 1
    assert retried.outcome == "CONFIRM_FAILED"


def test_a_transport_injected_binding_is_validated_and_never_reaches_the_tool() -> None:
    """The gRPC transport carries the proposal inside the context struct (issue 536)."""
    client = RecordingClient()
    copilot = agent(client)
    first = preview(copilot, start_workflow())
    binding = {
        "proposalId": first.data["proposalId"],
        "proposalHash": first.data["proposalHash"],
    }

    response = asyncio.run(
        copilot.run(
            start_workflow(binding).model_copy(update={"confirm_high_risk": True}),
            security(),
        )
    )

    assert len(client.executions("create_workflow_instance")) == 1
    assert response.data["id"] == "instance-1"
    # Request metadata must not leak into the payload that is hashed and sent to the tool.
    assert "proposalId" not in client.executions("create_workflow_instance")[0]["context"]
    assert "proposalHash" not in client.executions("create_workflow_instance")[0]["context"]
