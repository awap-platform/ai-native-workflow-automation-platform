#!/usr/bin/env node
/**
 * Base/overlay validation for the Kubernetes manifests (issue #186).
 *
 * - renders every overlay with `kubectl kustomize`;
 * - asserts the environment namespace, host, TLS secret, replicas, HPA bounds,
 *   feature flags and image tags are the expected ones;
 * - optionally validates with kubeconform (`--kubeconform`);
 * - optionally applies the non-secret documents to a kind cluster with a
 *   server-side dry run (`--kind`).
 */

import { spawnSync } from "node:child_process";
import { pathToFileURL } from "node:url";
import { parseAllDocuments, stringify } from "yaml";

/** Workload contracts enforced on every overlay (issue #406). */
export const WORKLOAD_EXPECTATIONS = Object.freeze({
  "awap-backend": Object.freeze({
    container: "backend",
    image: "ghcr.io/awap-platform/awap-backend",
    port: 8080,
    liveness: "/actuator/health/liveness",
    readiness: "/actuator/health/readiness",
    serviceAccount: "awap-backend",
  }),
  "awap-frontend": Object.freeze({
    container: "frontend",
    image: "ghcr.io/awap-platform/awap-frontend",
    port: 3000,
    liveness: "/api/health/live",
    readiness: "/api/health/ready",
    serviceAccount: "awap-frontend",
  }),
  "awap-ai-layer": Object.freeze({
    container: "ai-layer",
    image: "ghcr.io/awap-platform/awap-ai-layer",
    port: 8000,
    liveness: "/api/v1/health/live",
    readiness: "/api/v1/health/ready",
    serviceAccount: "awap-ai-layer",
  }),
});

export const OVERLAY_EXPECTATIONS = {
  dev: {
    namespace: "awap-dev",
    host: "dev.awap.local",
    tlsSecret: "awap-dev-tls",
    // Replicas are owned by the HPA only; the overlay tunes min/max below.
    hpa: { backend: [1, 3], frontend: [1, 3], ai: [1, 2] },
    pdbMinAvailable: 1,
    featureAi: "false",
  },
  staging: {
    namespace: "awap-staging",
    host: "staging.awap.local",
    tlsSecret: "awap-staging-tls",
    hpa: { backend: [2, 6], frontend: [2, 4], ai: [1, 3] },
    pdbMinAvailable: 1,
    featureAi: "true",
  },
  prod: {
    namespace: "awap-prod",
    host: "awap.example.com",
    tlsSecret: "awap-prod-tls",
    hpa: { backend: [3, 12], frontend: [3, 8], ai: [2, 6] },
    pdbMinAvailable: 2,
    featureAi: "true",
  },
  dr: {
    namespace: "awap-dr",
    host: "dr.awap.example.com",
    tlsSecret: "awap-dr-tls",
    hpa: { backend: [3, 12], frontend: [3, 8], ai: [2, 6] },
    pdbMinAvailable: 2,
    featureAi: "true",
  },
};

const DIGEST = /^[^@]+@sha256:[a-f0-9]{64}$/;

/** Issue #420: keys the application workloads consume from the dependency-endpoint ConfigMap. */
export const DEPENDENCY_ENDPOINT_KEYS = Object.freeze([
  "MINIO_ENDPOINT",
  "KAFKA_BOOTSTRAP_SERVERS",
  "OTLP_ENDPOINT",
  "OPENSEARCH_ENDPOINT",
  "REDIS_URL",
  "REDIS_HOST",
  "DB_HOST",
  "PROMETHEUS_ENDPOINT",
  "GRAFANA_ENDPOINT",
  "VAULT_ADDR",
  "DEBEZIUM_ENDPOINT",
]);

/** Extracts the host name from a JDBC URL, a scheme URL or a `host:port` pair. */
export function endpointHost(value) {
  if (typeof value !== "string" || value.length === 0) {
    return null;
  }
  const jdbc = /^jdbc:[^:]+:\/\/([^/:?]+)/.exec(value);
  if (jdbc) {
    return jdbc[1];
  }
  const url = /^[a-z][a-z0-9+.-]*:\/\/([^/:?#]+)/i.exec(value);
  if (url) {
    return url[1];
  }
  const hostPort = /^([A-Za-z0-9._-]+):\d+$/.exec(value);
  if (hostPort) {
    return hostPort[1];
  }
  // A bare service name such as DB_HOST=postgres.
  return /^[A-Za-z0-9._-]+$/.test(value) ? value : null;
}

/** True when the image is either digest-pinned or uses this environment's immutable tag. */
export function isImmutableImage(image, expectedName, env) {
  if (typeof image !== "string") {
    return false;
  }
  if (image === `${expectedName}:${env}`) {
    return true;
  }
  return DIGEST.test(image) && image.startsWith(`${expectedName}@`);
}

export const ENVIRONMENTS = Object.keys(OVERLAY_EXPECTATIONS);

export function expectedOverlay(env) {
  const expectation = OVERLAY_EXPECTATIONS[env];
  if (!expectation) {
    throw new Error(`Unknown environment: ${env}`);
  }
  return expectation;
}

/** Parses a multi-document YAML stream. */
export function parseDocuments(text) {
  return parseAllDocuments(text)
    .map((document) => document.toJS())
    .filter((document) => document && typeof document === "object");
}

export function findByKindAndName(docs, kind, name) {
  return docs.find((doc) => doc.kind === kind && doc.metadata?.name === name);
}

/** Returns the generated Argo CD ApplicationSet list elements. */
export function applicationSetElements() {
  return ENVIRONMENTS.map((env) => ({
    env,
    namespace: expectedOverlay(env).namespace,
    path: `infra/k8s/overlays/${env}`,
  }));
}

/**
 * Validates a rendered overlay; returns an array of human-readable errors.
 *
 * `options.requireDigest` upgrades the image rule from "immutable environment tag or digest" to
 * "digest only", which the release pipeline enables once it writes the pushed digests.
 */
export function validateOverlay(env, text, options = {}) {
  const expectation = expectedOverlay(env);
  const docs = parseDocuments(text);
  const errors = [];
  const check = (condition, message) => {
    if (!condition) {
      errors.push(message);
    }
  };

  const namespace = findByKindAndName(docs, "Namespace", expectation.namespace);
  check(namespace, `namespace ${expectation.namespace} is missing`);
  for (const label of [
    "pod-security.kubernetes.io/enforce",
    "pod-security.kubernetes.io/audit",
    "pod-security.kubernetes.io/warn",
  ]) {
    check(
      namespace?.metadata?.labels?.[label] === "restricted",
      `namespace ${expectation.namespace} must set ${label}=restricted`,
    );
  }

  for (const doc of docs) {
    if (doc.kind === "Namespace") {
      continue;
    }
    check(
      doc.metadata?.namespace === expectation.namespace,
      `${doc.kind}/${doc.metadata?.name} has namespace ${doc.metadata?.namespace}, expected ${expectation.namespace}`,
    );
  }

  const ingress = findByKindAndName(docs, "Ingress", "awap-ingress");
  check(
    ingress?.spec?.rules?.[0]?.host === expectation.host,
    `ingress host is ${ingress?.spec?.rules?.[0]?.host}, expected ${expectation.host}`,
  );
  check(
    ingress?.spec?.tls?.[0]?.secretName === expectation.tlsSecret,
    `ingress TLS secret is ${ingress?.spec?.tls?.[0]?.secretName}, expected ${expectation.tlsSecret}`,
  );
  const ingressPaths = ingress?.spec?.rules?.[0]?.http?.paths ?? [];
  check(
    !ingressPaths.some((path) => path.path === "/ai"),
    "ingress exposes /ai; the AI layer must stay internal (issue #401/#406)",
  );
  // Issue #409: metrics are scraped in-cluster; /actuator must never be internet-reachable.
  check(
    !ingressPaths.some((path) => String(path.path).startsWith("/actuator")),
    "ingress exposes /actuator; metrics must stay internal (issue #409)",
  );

  for (const [name, workload] of Object.entries(WORKLOAD_EXPECTATIONS)) {
    const deployment = findByKindAndName(docs, "Deployment", name);
    const podSpec = deployment?.spec?.template?.spec;
    const container = podSpec?.containers?.find((entry) => entry.name === workload.container);
    const renderedImage = container?.image;

    // Issue #406: the HPA is the only replica owner.
    check(
      !Object.hasOwn(deployment?.spec ?? {}, "replicas"),
      `${name} sets spec.replicas; the HPA must be the only owner`,
    );
    const hpa = findByKindAndName(docs, "HorizontalPodAutoscaler", name);
    check(
      hpa?.spec?.scaleTargetRef?.name === name,
      `${name} has no HPA targeting it; replicas would have no owner`,
    );

    check(
      isImmutableImage(renderedImage, workload.image, env) &&
        !String(renderedImage).endsWith(":latest") &&
        (!options.requireDigest || String(renderedImage).includes("@sha256:")),
      options.requireDigest
        ? `${name} image ${renderedImage} must be pinned as ${workload.image}@sha256:<digest>`
        : `${name} image is ${renderedImage}, expected ${workload.image}:${env} or a digest`,
    );
    check(
      container?.resources?.requests?.cpu && container?.resources?.requests?.memory,
      `${name} is missing CPU/memory requests; the HPA cannot scale on utilization`,
    );
    check(
      container?.resources?.limits?.cpu && container?.resources?.limits?.memory,
      `${name} is missing CPU/memory limits`,
    );
    check(
      (podSpec?.topologySpreadConstraints?.length ?? 0) > 0,
      `${name} is missing topologySpreadConstraints`,
    );

    // Probes: liveness must be process-only, readiness may include dependencies.
    for (const [probe, path] of [
      ["startupProbe", workload.liveness],
      ["livenessProbe", workload.liveness],
      ["readinessProbe", workload.readiness],
    ]) {
      check(
        container?.[probe]?.httpGet?.path === path &&
          container?.[probe]?.httpGet?.port === workload.port,
        `${name} ${probe} must probe ${path}:${workload.port}`,
      );
    }
    check(
      (container?.startupProbe?.failureThreshold ?? 0) >= 30 &&
        container?.startupProbe?.periodSeconds <= 5,
      `${name} startupProbe must allow at least 150s for migrations (30 × 5s)`,
    );

    // Pod/container security context.
    check(
      podSpec?.securityContext?.runAsNonRoot === true,
      `${name} pod must set runAsNonRoot: true`,
    );
    check(
      podSpec?.securityContext?.seccompProfile?.type === "RuntimeDefault",
      `${name} pod must set seccompProfile RuntimeDefault`,
    );
    check(
      container?.securityContext?.allowPrivilegeEscalation === false,
      `${name} container must set allowPrivilegeEscalation: false`,
    );
    check(
      container?.securityContext?.readOnlyRootFilesystem === true,
      `${name} container must set readOnlyRootFilesystem: true`,
    );
    check(
      (container?.securityContext?.capabilities?.drop ?? []).includes("ALL"),
      `${name} container must drop ALL capabilities`,
    );
    check(
      podSpec?.serviceAccountName === workload.serviceAccount &&
        findByKindAndName(docs, "ServiceAccount", workload.serviceAccount),
      `${name} must use the dedicated ServiceAccount ${workload.serviceAccount}`,
    );
    check(
      podSpec?.automountServiceAccountToken === false,
      `${name} must set automountServiceAccountToken: false`,
    );
    check(
      (podSpec?.terminationGracePeriodSeconds ?? 0) >= 30,
      `${name} must set terminationGracePeriodSeconds >= 30`,
    );
    check(
      (container?.lifecycle?.preStop !== undefined),
      `${name} must define a preStop hook so the endpoint drains before exit`,
    );
    check(
      (container?.volumeMounts ?? []).some((mount) => mount.mountPath === "/tmp"),
      `${name} must mount a writable /tmp emptyDir for the read-only root filesystem`,
    );
  }

  // Issue #420: dependency Services resolve the names in the endpoint ConfigMap. Every referenced
  // host must exist as a Service, and every managed ExternalName must be patched per environment.
  const dependencyServices = new Set(
    docs
      .filter((doc) => doc.kind === "Service")
      .map((service) => service.metadata?.name),
  );
  const endpointConfig = findByKindAndName(docs, "ConfigMap", "awap-dependency-endpoints");
  check(endpointConfig, "ConfigMap awap-dependency-endpoints is missing");
  for (const key of DEPENDENCY_ENDPOINT_KEYS) {
    check(
      endpointConfig?.data?.[key],
      `dependency endpoint ${key} is missing from awap-dependency-endpoints`,
    );
  }
  for (const [key, value] of Object.entries(endpointConfig?.data ?? {})) {
    const host = endpointHost(value);
    check(
      !host || dependencyServices.has(host),
      `dependency endpoint ${key}=${value} resolves to a Service ${host} that is not defined`,
    );
  }
  for (const service of docs.filter((doc) => doc.kind === "Service")) {
    if (service.spec?.type !== "ExternalName") {
      continue;
    }
    check(
      service.spec?.externalName && service.spec.externalName !== "managed.invalid",
      `Service ${service.metadata?.name} still has the placeholder externalName`,
    );
    if (env !== "dev") {
      check(
        String(service.spec?.externalName ?? "").includes(`.${env}.`),
        `Service ${service.metadata?.name} externalName ${service.spec?.externalName} is not ${env}-specific`,
      );
    }
  }

  // Issue #420: a stateful dependency must survive voluntary disruptions and expose probes.
  for (const stateful of docs.filter((doc) => doc.kind === "StatefulSet")) {
    const app = stateful.spec?.template?.metadata?.labels?.app;
    check(
      docs.some(
        (doc) =>
          doc.kind === "PodDisruptionBudget" &&
          doc.spec?.selector?.matchLabels?.app === app,
      ),
      `StatefulSet ${stateful.metadata?.name} has no PodDisruptionBudget`,
    );
    for (const container of stateful.spec?.template?.spec?.containers ?? []) {
      check(
        container.readinessProbe && container.livenessProbe,
        `StatefulSet ${stateful.metadata?.name} container ${container.name} is missing probes`,
      );
    }
  }

  // Every non-ExternalName Service needs a NetworkPolicy selecting the same pods.
  for (const service of docs.filter(
    (doc) => doc.kind === "Service" && doc.spec?.type !== "ExternalName",
  )) {
    const app = service.spec?.selector?.app;
    check(
      docs.some(
        (doc) =>
          doc.kind === "NetworkPolicy" &&
          doc.spec?.podSelector?.matchLabels?.app === app,
      ),
      `Service ${service.metadata?.name} (app=${app}) has no matching NetworkPolicy`,
    );
  }

  const hpaExpectations = {
    "awap-backend": "backend",
    "awap-frontend": "frontend",
    "awap-ai-layer": "ai",
  };
  for (const [name, key] of Object.entries(hpaExpectations)) {
    const hpa = findByKindAndName(docs, "HorizontalPodAutoscaler", name);
    const [min, max] = expectation.hpa[key];
    check(
      hpa?.spec?.minReplicas === min && hpa?.spec?.maxReplicas === max,
      `${name} HPA is ${hpa?.spec?.minReplicas}-${hpa?.spec?.maxReplicas}, expected ${min}-${max}`,
    );
    check(
      (hpa?.spec?.behavior?.scaleUp?.policies?.length ?? 0) > 0,
      `${name} HPA is missing scaleUp behavior policies`,
    );
    check(
      (hpa?.spec?.behavior?.scaleDown?.policies?.length ?? 0) > 0 &&
        hpa?.spec?.behavior?.scaleDown?.stabilizationWindowSeconds > 0,
      `${name} HPA is missing scaleDown stabilization`,
    );
  }

  for (const deployment of ["awap-backend", "awap-frontend", "awap-ai-layer"]) {
    const pdb = findByKindAndName(docs, "PodDisruptionBudget", `${deployment}-pdb`);
    check(
      pdb?.spec?.minAvailable === expectation.pdbMinAvailable,
      `${deployment}-pdb minAvailable is ${pdb?.spec?.minAvailable}, expected ${expectation.pdbMinAvailable}`,
    );
  }

  const flags = docs.find(
    (doc) => doc.kind === "ConfigMap" && doc.metadata?.name?.startsWith("awap-feature-flags"),
  );
  check(
    flags?.data?.ENVIRONMENT === env,
    `feature flag ENVIRONMENT is ${flags?.data?.ENVIRONMENT}, expected ${env}`,
  );
  check(
    flags?.data?.FEATURE_AI_STEPS === expectation.featureAi,
    `feature flag FEATURE_AI_STEPS is ${flags?.data?.FEATURE_AI_STEPS}, expected ${expectation.featureAi}`,
  );

  const store = findByKindAndName(docs, "SecretStore", "awap-vault");
  check(store, "SecretStore awap-vault is missing");
  for (const name of [
    "awap-backend-secrets",
    "awap-infra-secrets",
    "awap-dr-secrets",
    "awap-backups-secret-key",
  ]) {
    const external = findByKindAndName(docs, "ExternalSecret", name);
    check(external, `ExternalSecret ${name} is missing`);
    check(
      (external?.spec?.data?.length ?? 0) > 0,
      `ExternalSecret ${name} has no explicit data entries`,
    );
    check(
      external?.spec?.data?.every((entry) =>
        String(entry.remoteRef?.key ?? "").startsWith(`awap-${env}/`),
      ),
      `ExternalSecret ${name} does not use the awap-${env} Vault path`,
    );
  }

  return { errors, docs };
}

/**
 * Issue #420: every environment must expose the same dependency endpoint keys so a promotion cannot
 * silently lose a setting. Values may differ (managed endpoints), the key set must not.
 */
export function validateOverlayDrift(docsByEnv) {
  const errors = [];
  const expected = new Set(DEPENDENCY_ENDPOINT_KEYS);
  for (const env of ENVIRONMENTS) {
    const endpoints = findByKindAndName(
      docsByEnv[env] ?? [],
      "ConfigMap",
      "awap-dependency-endpoints",
    );
    const keys = new Set(Object.keys(endpoints?.data ?? {}));
    for (const key of expected) {
      if (!keys.has(key)) {
        errors.push(`${env} is missing dependency endpoint ${key}`);
      }
    }
    for (const key of keys) {
      if (!expected.has(key)) {
        errors.push(`${env} defines dependency endpoint ${key} that the contract does not`);
      }
    }
  }
  return errors;
}

function run(command, args, options) {
  return spawnSync(command, args, { encoding: "utf8", ...options });
}

export function main(
  argv = process.argv.slice(2),
  cwd = process.cwd(),
  exec = run,
  log = console.log,
) {
  let failed = false;
  const docsByEnv = {};

  if (argv.includes("--metrics")) {
    const metrics = exec(
      "kubectl",
      [
        "get",
        "apiservice",
        "v1beta1.metrics.k8s.io",
        "-o",
        "jsonpath={.status.conditions[?(@.type=='Available')].status}",
      ],
      { cwd },
    );
    if (metrics.status !== 0 || metrics.stdout.trim() !== "True") {
      log(`FAIL: metrics-server is not available: ${metrics.stderr || metrics.stdout}`);
      failed = true;
    } else {
      log("OK: metrics-server is available.");
    }
  }

  for (const env of ENVIRONMENTS) {
    const result = exec("kubectl", ["kustomize", `infra/k8s/overlays/${env}`], { cwd });
    if (result.status !== 0) {
      log(`FAIL: kustomize build ${env}: ${result.stderr || result.stdout}`);
      failed = true;
      continue;
    }
    const { errors, docs } = validateOverlay(env, result.stdout, {
      requireDigest: argv.includes("--require-digest"),
    });
    docsByEnv[env] = docs;
    if (errors.length > 0) {
      for (const error of errors) {
        log(`FAIL: ${env}: ${error}`);
      }
      failed = true;
      continue;
    }
    log(
      `OK: ${env} overlay renders with the expected namespace, host, probes, securityContext, HPA and flags.`,
    );

    if (argv.includes("--kubeconform")) {
      const conform = exec(
        "kubeconform",
        ["-strict", "-summary", "-ignore-missing-schemas", "-"],
        {
          cwd,
          input: result.stdout,
        },
      );
      if (conform.status !== 0) {
        log(`FAIL: kubeconform ${env}: ${conform.stderr || conform.stdout}`);
        failed = true;
      } else {
        log(`OK: ${env} overlay passes kubeconform.`);
      }
    }

    if (argv.includes("--kind")) {
      // A server-side dry run validates against existing objects; create the
      // overlay namespace first (the kind cluster is throwaway).
      const namespaceDoc = docs.find((doc) => doc.kind === "Namespace");
      if (namespaceDoc) {
        const created = exec("kubectl", ["apply", "-f", "-"], {
          cwd,
          input: stringify(namespaceDoc),
        });
        if (created.status !== 0) {
          log(`FAIL: kind namespace ${env}: ${created.stderr || created.stdout}`);
          failed = true;
          continue;
        }
      }
      const nonSecret = docs
        .filter(
          (doc) =>
            doc.kind !== "ExternalSecret" &&
            doc.kind !== "SecretStore" &&
            doc.kind !== "ClusterSecretStore",
        )
        .map((doc) => stringify(doc))
        .join("---\n");
      const apply = exec("kubectl", ["apply", "--dry-run=server", "-f", "-"], {
        cwd,
        input: nonSecret,
      });
      if (apply.status !== 0) {
        log(`FAIL: kind dry-run ${env}: ${apply.stderr || apply.stdout}`);
        failed = true;
      } else {
        log(`OK: ${env} overlay is accepted by the kind cluster (server dry-run).`);
      }
    }
  }

  for (const error of validateOverlayDrift(docsByEnv)) {
    log(`FAIL: overlay drift: ${error}`);
    failed = true;
  }
  return failed ? 1 : 0;
}

const invokedDirectly =
  process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;
if (invokedDirectly) {
  process.exitCode = main();
}
