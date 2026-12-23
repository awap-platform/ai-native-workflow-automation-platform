# Notification delivery transports (issue #204)

The e-mail, SMS and push adapters perform real provider calls behind
`NotificationChannelAdapter`. Each call is bounded, every failure is classified as permanent or
retryable, and the provider message id is stored on the delivery row.

## Configuration

Everything lives under `awap.notification.providers`. A transport is **disabled by default**, which
keeps the previous log-only behaviour for developer stacks without provider credentials. Enabling a
transport without its host/endpoint/token **fails fast at startup** — a misconfigured deployment can
never silently drop notifications.

| Setting | Env var | Default | Meaning |
|---|---|---|---|
| `providers.email.enabled` | `NOTIFICATION_EMAIL_ENABLED` | `false` | enable SMTP delivery |
| `providers.email.host` | `NOTIFICATION_SMTP_HOST` | — (required when enabled) | SMTP relay host |
| `providers.email.port` | `NOTIFICATION_SMTP_PORT` | `587` | SMTP relay port |
| `providers.email.username` | `NOTIFICATION_SMTP_USERNAME` | — | SMTP user (auth enabled when set) |
| `providers.email.password` | `NOTIFICATION_SMTP_PASSWORD` | — | SMTP password |
| `providers.email.from` | `NOTIFICATION_EMAIL_FROM` | `no-reply@awap.local` | envelope From |
| `providers.email.starttls` | `NOTIFICATION_SMTP_STARTTLS` | `true` | STARTTLS on the relay |
| `providers.email.timeout-ms` | `NOTIFICATION_SMTP_TIMEOUT_MS` | `5000` | connect + read + write timeout |
| `providers.sms.enabled` | `NOTIFICATION_SMS_ENABLED` | `false` | enable the SMS gateway |
| `providers.sms.endpoint` | `NOTIFICATION_SMS_ENDPOINT` | — (required) | gateway POST URL |
| `providers.sms.token` | `NOTIFICATION_SMS_TOKEN` | — (required) | bearer token |
| `providers.sms.sender` | `NOTIFICATION_SMS_SENDER` | `AWAP` | sender id |
| `providers.sms.timeout-ms` | `NOTIFICATION_SMS_TIMEOUT_MS` | `5000` | request timeout |
| `providers.push.enabled` | `NOTIFICATION_PUSH_ENABLED` | `false` | enable the push gateway |
| `providers.push.endpoint` | `NOTIFICATION_PUSH_ENDPOINT` | — (required) | FCM/APNs-compatible POST URL |
| `providers.push.token` | `NOTIFICATION_PUSH_TOKEN` | — (required) | bearer token |
| `providers.push.timeout-ms` | `NOTIFICATION_PUSH_TIMEOUT_MS` | `5000` | request timeout |

### Secrets

Never commit provider credentials. Supply them from the deployment secret store or Vault; the
application imports `optional:vault://` and binds the same keys:

```sh
vault kv put secret/awap \
  awap.notification.providers.email.username="$SMTP_USER" \
  awap.notification.providers.email.password="$SMTP_PASSWORD" \
  awap.notification.providers.sms.token="$SMS_TOKEN" \
  awap.notification.providers.push.token="$PUSH_TOKEN"
```

The adapters never log the token, the password or the rendered body. The SMS/push logs only carry the
tenant and the body length; the SMTP log only carries the recipient and the subject when the
transport is disabled. Rotation is covered by [secret-rotation.md](secret-rotation.md).

## Wire payloads

| Channel | Request | Provider id field |
|---|---|---|
| E-mail | SMTP `MAIL FROM`/`RCPT TO` + MIME body; a `Message-ID` header is generated and returned | `Message-ID` |
| SMS | `POST <endpoint>` with `Authorization: Bearer <token>` and `{"to","message","sender"}` | `id`, `message_id`, `messageId` |
| Push | `POST <endpoint>` with `Authorization: Bearer <token>` and `{"token","notification":{"title","body"}}` | `name`, `id`, `message_id`, `messageId` |

The provider id is stored in `notification_deliveries.provider_message_id` (V53) after a successful
dispatch, so support can join a delivery row with the provider's own bounce/complaint/receipt feed:

```sql
SET awap.tenant_id = '<tenant-uuid>';
SELECT id, channel, recipient, status, attempts, provider_message_id, created_at
FROM notification_deliveries
WHERE tenant_id = '<tenant-uuid>'
ORDER BY created_at DESC
LIMIT 20;
```

## Error classification

| Failure | Classification | Behaviour |
|---|---|---|
| SMTP `AuthenticationFailedException` | permanent (`SMTP_AUTH_FAILED`) | `FAILED`, dead-lettered, alert |
| SMTP 5xx recipient reply (`SMTPSendFailedException` ≥ 550) | permanent bounce (`SMTP_BOUNCE`) | `FAILED` + recipient suppressed |
| SMTP 4xx reply | retryable (`SMTP_TEMPORARY`) | retry scheduler |
| SMTP invalid address | permanent (`SMTP_ADDRESS_INVALID`) | `FAILED` |
| SMTP IO / connect / read timeout | retryable (`SMTP_IO`) | retry scheduler |
| HTTP 4xx (except 408/429) | permanent (`*_REJECTED`) | `FAILED` |
| HTTP 4xx mentioning bounce/complaint/suppressed/unsubscribed | permanent bounce (`*_BOUNCE`) | `FAILED` + recipient suppressed |
| HTTP 408 / 429 | retryable (`*_RETRYABLE`) | retry scheduler |
| HTTP 5xx | retryable (`*_UNAVAILABLE`) | retry scheduler |
| HTTP 1xx/3xx | permanent (`*_UNEXPECTED_STATUS`) | `FAILED` |
| Timeout / connection reset / IO | retryable (`*_IO`) | retry scheduler |

Retryable failures are handed to `NotificationRetryWorker`/`NotificationRetryScheduler` (see runbook
O11); the consumer never sleeps and the first attempt is bounded by the configured timeout.

## Recipient validation and tenant ownership

`NotificationRecipients.validate` runs **before** the provider call:

- the message must carry a tenant id (every delivery is built from a tenant-scoped row);
- `EMAIL` must look like `local@domain.tld`, `SMS` must be E.164 (`+905551234567`), `PUSH` must be a
  device token of at least 16 URL-safe characters;
- `WEB` and `WEBHOOK` accept the stored recipient.

A rejected recipient becomes `FAILED` immediately with no provider call and is dead-lettered, so a
typo cannot burn the retry budget.

## Bounce and complaint suppression

A permanent bounce or complaint inserts the recipient into `notification_suppressions` (V54,
tenant-scoped, RLS-protected). Later deliveries to the same `(tenant, channel, recipient)` are marked
`FAILED` with `RECIPIENT_SUPPRESSED` and never reach the provider. The suppression counter is
`awap.notification.suppressed{channel,reason}`; the delivery is not retried and the suppression list
is only appended (delete a row deliberately after a verified fix/re-consent).

## Delivery operations visibility (phase 7)

The inbox is the operator-facing view of the same delivery rows:

- Each row carries `status`, `attempts`, `nextAttemptAt` and `lastError`, so a `RETRYING` delivery
  explains when the scheduler will try again and a `FAILED` delivery explains why it stopped.
- `GET /api/v1/notifications/suppressions` returns the tenant-suppressed recipients with channel,
  recipient, reason and timestamp. It is read-only: there is no un-suppress endpoint, and a bounce or
  complaint is permanent for that channel/recipient pair.
- Duplicate requests remain one row: the backend de-duplication key suppresses the repeat, so the
  inbox never shows the same delivery twice.

See [`ui-ux/phase-7-documents-notifications.md`](ui-ux/phase-7-documents-notifications.md) for the UI
behaviour and the honest limitations (bulk actions are a client-side fan-out over idempotent PATCHes).

## Tests

- `NotificationSuppressionServiceTest` / `NotificationSuppressionControllerWebMvcTest` prove the
  read-only suppression projection, its tenant scope and the `INSTANCE_READ` requirement.

- `EmailChannelAdapterITest` starts GreenMail and asserts the rendered subject, body, recipient and
  `Message-ID` that the adapter returned.
- `HttpProviderAdapterTest` runs a JDK HTTP fake provider and asserts the SMS/push JSON payload, the
  bearer header, the recorded id, and every classification branch (4xx, 429, 5xx, 302, timeout,
  connection refused, bounce/complaint bodies).
- `EmailChannelAdapterTest` covers the fail-fast configuration checks and the SMTP classification
  (auth, 5xx bounce, 4xx retry, address failure, IO timeout).
- `NotificationServiceTest` / `NotificationRetryWorkerTest` prove the recipient validation, the
  suppression pre-check, the bounce recording and the persisted provider id.

Run them with:

```sh
cd backend
mvn -B -pl identity -am test -Dtest='EmailChannelAdapter*,HttpProviderAdapterTest,Notification*Test'
```

## Rollback

Disable a transport (`NOTIFICATION_*_ENABLED=false`) to fall back to the log-only adapter without a
redeploy of code; the delivery rows keep their provider ids for audit. Reverting V53/V54 is
destructive (it drops the provider id and the suppression list) and only allowed after the release
that introduced them is fully rolled back.

## Chat channels: Slack and Microsoft Teams (Phase 3)

Slack and Teams are incoming-webhook transports. The recipient stored on the delivery row is the
tenant's webhook URL; both adapters enforce an HTTPS-only host allowlist before any HTTP call
(`hooks.slack.com` for Slack; `webhook.office.com`, `webhook.office365.com`, `logic.azure.com` and
`environment.api.powerplatform.com` for Teams), never follow redirects and use the same retry/DLQ
classification as the other HTTP providers.

| Setting | Env var | Default | Meaning |
|---|---|---|---|
| `providers.slack.enabled` | `NOTIFICATION_SLACK_ENABLED` | `false` | enable real Slack webhook delivery |
| `providers.slack.timeout-ms` | `NOTIFICATION_SLACK_TIMEOUT_MS` | `5000` | request timeout |
| `providers.teams.enabled` | `NOTIFICATION_TEAMS_ENABLED` | `false` | enable real Teams webhook delivery |
| `providers.teams.timeout-ms` | `NOTIFICATION_TEAMS_TIMEOUT_MS` | `5000` | request timeout |

- Slack payload: `{"text": "<subject>\n<body>"}`; a 2xx body with `ok:false` is classified as a
  permanent rejection (`SLACK_REJECTED`) unless the error contains `ratelimited` (retryable).
  The message `ts` is stored as the provider message id.
- Teams payload: an Adaptive Card wrapped in a `message` envelope with the subject as a bold
  TextBlock and the body as a wrapped TextBlock.
- Disabled transports keep the log-only behaviour and never make an outbound call.
- Recipient validation rejects non-HTTPS, userinfo, non-443 ports and look-alike hosts such as
  `evil-hooks.slack.com`, so a notification can never be redirected to an arbitrary target.
- Tests: `SlackChannelAdapterTest`, `TeamsChannelAdapterTest` and the new cases in
  `NotificationRecipientsTest` assert the wire payload, the retry classification and the allowlist.

## Mobile push device contract (issue #632)

Authenticated users manage their own devices under `/api/v1/device-tokens`:

1. `POST /api/v1/device-tokens` with `{"platform":"ANDROID|IOS|WEB","token":"<provider token>"}`
   registers the FCM/APNs token. Tokens are 16 to 4096 URL-safe characters
   (`[A-Za-z0-9_.:-]`). The response is masked (`***<last4>`); the raw token is stored
   AES-256-GCM encrypted (key: `awap.notification.device-token-key`) with a SHA-256 hash for
   uniqueness. Each user is capped at `awap.notification.max-device-tokens` active devices
   (default 10).
2. `POST /api/v1/device-tokens/refresh` touches `last_seen_at` without duplicating the row.
3. `GET /api/v1/device-tokens` lists the caller's active devices (masked).
4. `DELETE /api/v1/device-tokens/{id}` revokes one of the caller's devices. Foreign ids return
   the same 404 shape.

The `PUSH` channel treats the recipient as a tenant user id and fans the notification out to
every active token of that user through the existing retry/DLQ pipeline. Provider message ids
are stored on each delivery row. A permanent provider rejection revokes the token immediately
(bound for both the first attempt and the retry worker); retryable failures leave the token
active. Deleting a user revokes all of their tokens. When the user has no active token the
send is skipped and counted on `awap_push_notifications_skipped_total{reason="no_active_token"}`.

Metrics: `awap_push_devices_registered_total{platform}`,
`awap_push_notifications_sent_total`, `awap_push_notifications_skipped_total{reason}`,
`awap_push_tokens_revoked_total{reason}`.

## Tenant Slack and Teams destinations (issue #634)

Tenant admins manage `/api/v1/admin/chat-destinations` (GET/POST, PUT/DELETE `/{id}`, PATCH
`/{id}/toggle`, POST `/{id}/test`, POST `/test`). Each destination has a unique (case-insensitive)
tenant-scoped name, a `SLACK` or `TEAMS` channel, an encrypted webhook URL (`webhook_ciphertext`,
encrypted via AES-256-GCM), an enabled flag and soft-delete timestamp. Responses and audit rows
only expose a masked URL (`https://host/***`); the raw URL is never logged or returned.

URL validation reuses the adapter allowlist (`hooks.slack.com` for Slack and the documented
Microsoft hosts for Teams), requires HTTPS, rejects userinfo, non-443 ports, look-alike hosts and
IP literals, and the probe transport follows no redirects with bounded 3s timeout/body. The test
endpoint is rate limited to 5 probes per minute per tenant+user (HTTP 429). At send time
`ChatDestinationResolver` resolves the first enabled, non-deleted destination for SLACK/TEAMS;
when none exists the delivery fails visibly through the normal permanent-failure path. Audit
actions: `CHAT_DESTINATION_CREATED|UPDATED|DELETED|TESTED`; metrics:
`awap_notification_chat_destinations_changed_total{action,channel}` and
`awap_notification_chat_destinations_probed_total{channel,result}`.

### Test-only webhook allowlist seam (issue #635)

`awap.notification.chat-destinations.test-http-hosts` (`CHAT_DESTINATION_TEST_HTTP_HOSTS`) is
empty by default, so production keeps the strict HTTPS provider allowlist. Only the local Compose
stack sets it to `fake-webhook,localhost` so stack E2E specs can deliver to the in-network fake
webhook receiver over HTTP. The seam still rejects userinfo, empty paths and any host outside the
configured list.
