# Security Policy

This policy explains which versions of AWAP receive security fixes, how to report a vulnerability
privately, what is in scope and what you can expect from the maintainers.

## Supported versions

| Version | Supported |
|---|---|
| `main` (next release) | Yes |
| 1.7.x (latest released line) | Yes, fixes land on `main` and ship in the next release |
| 1.6.x and older | No |

Security fixes are released as patch or minor versions built from `main`. The fixed dependency
versions verified by each release are recorded in [`COMPATIBILITY.md`](COMPATIBILITY.md).

## Reporting a vulnerability

Use GitHub private vulnerability reporting:
[Report a vulnerability](https://github.com/awap-platform/ai-native-workflow-automation-platform/security/advisories/new).

Do not open a public issue, pull request or discussion for a suspected vulnerability, and do not
attach customer data, access tokens or exploit payloads to a report. Private vulnerability reporting
is enabled for this repository; the verified security settings are recorded in
[`docs/repository-governance.md`](docs/repository-governance.md). Include the affected version or
commit, the component, reproduction steps on a synthetic tenant, and the impact you observed.

## Scope

In scope: the backend API and engine (`backend/`), the web frontend (`frontend/`), the AI Copilot
layer (`ai-layer/`), the Kubernetes manifests and local stack (`infra/`), the CI and release
workflows (`.github/workflows/`), and the committed security and compliance tooling (`scripts/`).

Out of scope: vulnerabilities in third-party services that the operator configures (cloud provider,
identity provider, SMTP relay, LLM endpoint), social engineering, physical attacks, denial of service
through load saturation, automated scanner reports without a demonstrated impact, and findings that
require a compromised tenant administrator or an already-stolen credential.

## Response expectations

- We acknowledge a report within 2 business days.
- We complete the initial assessment (severity, affected versions, scope) within 5 business days.
- We aim to release a fix or a documented mitigation for a High or Critical finding within 30 days,
  and for other findings in the next scheduled release.
- We keep the reporter informed at each milestone and credit reporters in the release notes unless
  anonymity is requested.

## Safe harbor

We will not pursue legal action or ask GitHub to suspend an account for good-faith security research
that follows this policy, avoids privacy violations, data destruction and service disruption, and
gives us reasonable time to fix the finding before public disclosure. Disclose publicly only after a
fix is released or 90 days after the report, whichever comes first, and coordinate the timing with
the security owner.
