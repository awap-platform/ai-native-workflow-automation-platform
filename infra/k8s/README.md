# Kubernetes manifests

GitOps-managed manifests for the AWAP platform. Argo CD renders one overlay per
environment from the `main` branch; manual `kubectl apply` is only used for local
kind clusters.

## Layout

```
infra/k8s/
├── base/                 # environment-independent resources
│   ├── backend.yaml
│   ├── frontend.yaml
│   ├── ai-layer.yaml
│   ├── hpa.yaml
│   ├── ingress.yaml
│   ├── pg-backup-cronjob.yaml
│   ├── minio-replication-cronjob.yaml
│   ├── external-secrets.yaml
│   └── kustomization.yaml
├── platform/
│   ├── endpoints/        # awap-dependency-endpoints ConfigMap (stable Service names)
│   ├── dev/              # real Postgres, Redis, MinIO, OTel collector
│   └── managed/          # ExternalName Services for staging/prod dependencies
├── overlays/
│   ├── dev/              # awap-dev, dev.awap.local, HPA 1–3
│   ├── staging/          # awap-staging, staging.awap.local, HPA 2–6
│   └── prod/             # awap-prod, awap.example.com, HPA 3–12
├── argocd/applicationset.yaml
├── scripts/validate-overlays.mjs
└── debezium-connect.yaml
```

The base contains only values that are identical everywhere. Namespace, host,
TLS secret, HPA bounds, image tags, feature flags and managed dependency endpoints live in the
overlays. Workloads read dependency endpoints from the `awap-dependency-endpoints` ConfigMap, so the
base never embeds a provider hostname.

## Dependency layer (issue #420)

[ADR-0019](../../docs/adr/0019-kubernetes-dependency-layer.md) records the
managed-vs-in-cluster decision.
Dev/kind runs real PostgreSQL, Redis, MinIO and an OTel collector; Kafka, OpenSearch, Prometheus,
Grafana, Vault and Debezium are managed even in dev. Staging and production use managed services for
every dependency, exposed through `ExternalName` Services whose target each overlay patches.

The validator proves the contract on every PR:

- every endpoint host in `awap-dependency-endpoints` resolves to a Service in the same overlay;
- every managed `ExternalName` is patched and environment-specific;
- every `StatefulSet` has a PDB and probes;
- no Deployment sets `spec.replicas` while an HPA targets it;
- all overlays expose the same endpoint keys (no promotion drift).

`make k8s-smoke` runs the same checks locally. The `Kubernetes Overlays` CI job applies the dev
overlay in kind and waits for the in-cluster Postgres and Redis to become ready.

Workloads declare CPU/memory requests and limits, HPA scale behavior,
topology-spread constraints and PodDisruptionBudgets. See
[`docs/capacity-planning.md`](../../docs/capacity-planning.md).

| Environment | Namespace | Host | Backend replicas | HPA |
|---|---|---|---:|---|
| dev | `awap-dev` | `dev.awap.local` | 1 | 1–3 |
| staging | `awap-staging` | `staging.awap.local` | 2 | 2–6 |
| prod | `awap-prod` | `awap.example.com` | 3 | 3–12 |
| dr | `awap-dr` | `dr.awap.example.com` | 3 | 3–12 |

## Argo CD

[`argocd/applicationset.yaml`](argocd/applicationset.yaml) generates one
Application per environment (`awap-dev`, `awap-staging`, `awap-prod`, `awap-dr`). Each
application points at `infra/k8s/overlays/<env>` and targets the matching
namespace. The old single `argo-application.yaml` is removed to avoid two
applications managing the same manifests.

## Validate locally

```bash
node --test "infra/k8s/scripts/test/*.test.mjs"
node infra/k8s/scripts/validate-overlays.mjs --kubeconform
# Release gate once the pipeline writes digests:
node infra/k8s/scripts/validate-overlays.mjs --kubeconform --require-digest
```

`kubectl kustomize infra/k8s/overlays/dev` renders an overlay manually. CI runs
`kustomize build`, `kubeconform`, the production-policy checks (probes,
`securityContext`, ServiceAccount, NetworkPolicy coverage, HPA ownership, dependency Services and
overlay drift, no `latest` tag), the secret-key preflight for all four overlays, then installs
metrics-server and External Secrets in a throwaway kind cluster, applies the dev overlay and waits
for the in-cluster PostgreSQL and Redis to become ready.

## Promotion

1. Merge to `main`; Argo CD syncs `dev` first.
2. Verify the dev health endpoints and smoke tests.
3. Promote the image in `overlays/staging/kustomization.yaml` (environment tag or
   `@sha256:` digest), merge, and verify staging.
4. Promote the same immutable reference to `overlays/prod/kustomization.yaml`.
5. Never copy a production host, replica count, TLS secret or feature flag into
   a lower overlay; the validation script fails on drift.

## Secrets

Secrets are delivered by the **External Secrets Operator (ESO) + Vault** in
[`base/external-secrets.yaml`](base/external-secrets.yaml). Vault is the only
source of truth; the committed manifests contain no plaintext and no placeholder
ciphertext. `SecretStore` authenticates with the `awap-external-secrets` service
account and the per-environment `awap-<env>` Vault role.

The pre-deploy check proves every workload `secretKeyRef` is provided:

```bash
node infra/k8s/scripts/check-secret-keys.mjs
```

Rotation, bootstrap and rollback are documented in
[`docs/secret-rotation.md`](../../docs/secret-rotation.md). Plain-text `Secret`
manifests must never be committed.
