"use client";

import { useState } from "react";
import { useActiveRole } from "../../lib/hooks/useActiveRole";
import {
  useChatDestinations,
  useCreateChatDestination,
  useDeleteChatDestination,
  useTestChatDestination,
  useTestChatDestinationConnection,
  useToggleChatDestination,
} from "../../lib/hooks/useChatDestinations";
import { Button } from "../ui/button";
import { ErrorState, LoadingState } from "../ui/QueryState";

const ADMIN_ROLES = ["TENANT_ADMIN", "SYSTEM_ADMIN"];

function messageOf(error: unknown): string {
  return error instanceof Error && error.message ? error.message : "The request failed.";
}

export default function ChatDestinations() {
  const role = useActiveRole();
  const allowed = role !== null && ADMIN_ROLES.includes(role);
  const destinations = useChatDestinations(allowed);
  const create = useCreateChatDestination();
  const toggle = useToggleChatDestination();
  const remove = useDeleteChatDestination();
  const test = useTestChatDestination();
  const testConnection = useTestChatDestinationConnection();
  const [channel, setChannel] = useState("SLACK");
  const [name, setName] = useState("");
  const [webhookUrl, setWebhookUrl] = useState("");
  const [formError, setFormError] = useState<string | null>(null);
  const [testDetail, setTestDetail] = useState<string | null>(null);
  const [confirmId, setConfirmId] = useState<string | null>(null);

  if (!allowed) {
    return (
      <section data-testid="chat-destinations-readonly" className="awap-page">
        <h1 className="awap-page-title">Chat destinations</h1>
        <p>Only a tenant administrator can manage chat destinations.</p>
      </section>
    );
  }
  if (destinations.isLoading) {
    return <LoadingState label="Loading chat destinations..." />;
  }
  if (destinations.isError) {
    return (
      <ErrorState
        error={destinations.error}
        message="Failed to load chat destinations."
        onRetry={() => void destinations.refetch()}
      />
    );
  }

  async function submit(): Promise<void> {
    setFormError(null);
    try {
      await create.mutateAsync({ channel, name, webhookUrl });
      setName("");
      setWebhookUrl("");
    } catch (cause) {
      setFormError(messageOf(cause));
    }
  }

  async function testForm(): Promise<void> {
    setTestDetail(null);
    try {
      const result = await testConnection.mutateAsync({ channel, webhookUrl });
      setTestDetail(result.detail);
    } catch (cause) {
      setTestDetail(messageOf(cause));
    }
  }

  async function testRow(id: string): Promise<void> {
    try {
      const result = await test.mutateAsync(id);
      setTestDetail(result.detail);
    } catch (cause) {
      setTestDetail(messageOf(cause));
    }
  }

  return (
    <section className="awap-page" data-testid="chat-destinations">
      <h1 className="awap-page-title">Chat destinations</h1>
      <div data-testid="chat-destination-form">
        <label>
          Name
          <input
            data-testid="destination-name"
            value={name}
            onChange={(event) => setName(event.target.value)}
          />
        </label>
        <label>
          Channel
          <select
            data-testid="destination-channel"
            value={channel}
            onChange={(event) => setChannel(event.target.value)}
          >
            <option value="SLACK">SLACK</option>
            <option value="TEAMS">TEAMS</option>
          </select>
        </label>
        <label>
          Webhook URL
          <input
            data-testid="destination-url"
            value={webhookUrl}
            onChange={(event) => setWebhookUrl(event.target.value)}
          />
        </label>
        <Button type="button" data-testid="destination-test" onClick={() => void testForm()}>
          Test connection
        </Button>
        <Button type="button" data-testid="destination-create" onClick={() => void submit()}>
          Create destination
        </Button>
        {formError ? (
          <p role="alert" data-testid="chat-destination-error">
            {formError}
          </p>
        ) : null}
        {testDetail ? <p data-testid="chat-destination-test-detail">{testDetail}</p> : null}
      </div>
      <table>
        <tbody>
          {(destinations.data ?? []).map((destination) => (
            <tr key={destination.id} data-testid={`chat-destination-row-${destination.id}`}>
              <td>{destination.channel}</td>
              <td>{destination.name}</td>
              <td data-testid={`chat-destination-url-${destination.id}`}>
                {destination.webhookMasked}
              </td>
              <td>{destination.enabled ? "Enabled" : "Disabled"}</td>
              <td>
                <Button
                  type="button"
                  data-testid={`chat-destination-toggle-${destination.id}`}
                  onClick={() => toggle.mutate(destination.id)}
                >
                  {destination.enabled ? "Disable" : "Enable"}
                </Button>
                <Button
                  type="button"
                  data-testid={`chat-destination-test-${destination.id}`}
                  onClick={() => void testRow(destination.id)}
                >
                  Test
                </Button>
                {confirmId === destination.id ? (
                  <span>
                    <Button
                      type="button"
                      data-testid={`chat-destination-confirm-delete-${destination.id}`}
                      onClick={() => {
                        remove.mutate(destination.id);
                        setConfirmId(null);
                      }}
                    >
                      Confirm delete
                    </Button>
                    <Button
                      type="button"
                      data-testid={`chat-destination-cancel-delete-${destination.id}`}
                      onClick={() => setConfirmId(null)}
                    >
                      Cancel
                    </Button>
                  </span>
                ) : (
                  <Button
                    type="button"
                    data-testid={`chat-destination-delete-${destination.id}`}
                    onClick={() => setConfirmId(destination.id)}
                  >
                    Delete
                  </Button>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  );
}
