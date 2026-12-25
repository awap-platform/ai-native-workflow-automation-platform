import assert from "node:assert/strict";
import test from "node:test";
import { stringify } from "yaml";

import {
  applicationSetElements,
  DEPENDENCY_ENDPOINT_KEYS,
  endpointHost,
  ENVIRONMENTS,
  isImmutableImage,
  main,
  OVERLAY_EXPECTATIONS,
  parseDocuments,
  validateOverlay,
  validateOverlayDrift,
  WORKLOAD_EXPECTATIONS,
} from "../validate-overlays.mjs";

function render(docs) {
  return docs.map((doc) => stringify(doc)).join("---\n");
}

function find(docs, kind, name) {
  return docs.find((doc) => doc.kind === kind && doc.metadata?.name === name);
}

function docsForEnv(env) {
  const expectation = OVERLAY_EXPECTATIONS[env];
  const namespace = expectation.namespace;
  const docs = [];

  docs.push({
    apiVersion: "v1",
    kind: "Namespace",
    metadata: {
      name: namespace,
      labels: {
        environment: env,
        "pod-security.kubernetes.io/enforce": "restricted",
        "pod-security.kubernetes.io/audit": "restricted",
        "pod-security.kubernetes.io/warn": "restricted",
      },
    },
  });

  for (const [name, workload] of Object.entries(WORKLOAD_EXPECTATIONS)) {
    docs.push({
      apiVersion: "apps/v1",
      kind: "Deployment",
      metadata: { name, namespace },
      spec: {
        selector: { matchLabels: { app: name } },
        template: {
          metadata: { labels: { app: name } },
          spec: {
            serviceAccountName: workload.serviceAccount,
            automountServiceAccountToken: false,
            terminationGracePeriodSeconds: 30,
            securityContext: {
              runAsNonRoot: true,
              runAsUser: 10001,
              runAsGroup: 10001,
              fsGroup: 10001,
              seccompProfile: { type: "RuntimeDefault" },
            },
            topologySpreadConstraints: [
              {
                maxSkew: 1,
                topologyKey: "topology.kubernetes.io/zone",
                whenUnsatisfiable: "ScheduleAnyway",
              },
            ],
            containers: [
              {
                name: workload.container,
                image: `${workload.image}:${env}`,
                securityContext: {
                  allowPrivilegeEscalation: false,
                  readOnlyRootFilesystem: true,
                  capabilities: { drop: ["ALL"] },
                },
                resources: {
                  requests: { cpu: "100m", memory: "128Mi" },
                  limits: { cpu: "1", memory: "1Gi" },
                },
                volumeMounts: [{ name: "tmp", mountPath: "/tmp" }],
                startupProbe: {
                  httpGet: { path: workload.liveness, port: workload.port },
                  failureThreshold: 30,
                  periodSeconds: 5,
                },
                livenessProbe: {
                  httpGet: { path: workload.liveness, port: workload.port },
                },
                readinessProbe: {
                  httpGet: { path: workload.readiness, port: workload.port },
                },
                lifecycle: { preStop: { exec: { command: ["/bin/sh", "-c", "sleep 5"] } } },
              },
            ],
            volumes: [{ name: "tmp", emptyDir: {} }],
          },
        },
      },
    });
    docs.push({
      apiVersion: "v1",
      kind: "Service",
      metadata: { name, namespace },
      spec: {
        selector: { app: name },
        ports: [{ port: workload.port, targetPort: workload.port }],
      },
    });
    docs.push({
      apiVersion: "v1",
      kind: "ServiceAccount",
      metadata: { name: workload.serviceAccount, namespace },
      automountServiceAccountToken: false,
    });
    docs.push({
      apiVersion: "networking.k8s.io/v1",
      kind: "NetworkPolicy",
      metadata: { name: `${name}-ingress`, namespace },
      spec: { podSelector: { matchLabels: { app: name } }, policyTypes: ["Ingress"] },
    });
  }

  // Issue #420: dependency contract (Services + endpoint ConfigMap + a stateful dev dependency).
  for (const name of [
    "postgres",
    "redis",
    "kafka",
    "minio",
    "opensearch",
    "otel-collector",
    "prometheus",
    "grafana",
    "vault",
    "debezium",
  ]) {
    docs.push({
      apiVersion: "v1",
      kind: "Service",
      metadata: { name, namespace, annotations: { "awap.io/dependency": name } },
      spec: { type: "ExternalName", externalName: `${name}.managed.${env}.example` },
    });
  }
  docs.push({
    apiVersion: "v1",
    kind: "ConfigMap",
    metadata: { name: "awap-dependency-endpoints", namespace },
    data: {
      MINIO_ENDPOINT: "http://minio:9000",
      KAFKA_BOOTSTRAP_SERVERS: "kafka:9092",
      OTLP_ENDPOINT: "http://otel-collector:4318/v1/traces",
      OPENSEARCH_ENDPOINT: "http://opensearch:9200",
      REDIS_URL: "redis://redis:6379/0",
      REDIS_HOST: "redis",
      DB_HOST: "postgres",
      PROMETHEUS_ENDPOINT: "http://prometheus:9090",
      GRAFANA_ENDPOINT: "http://grafana:3000",
      VAULT_ADDR: "http://vault:8200",
      DEBEZIUM_ENDPOINT: "http://debezium:8083",
    },
  });
  docs.push({
    apiVersion: "apps/v1",
    kind: "StatefulSet",
    metadata: { name: "postgres", namespace },
    spec: {
      serviceName: "postgres",
      selector: { matchLabels: { app: "postgres" } },
      template: {
        metadata: { labels: { app: "postgres" } },
        spec: {
          containers: [
            {
              name: "postgres",
              readinessProbe: { exec: { command: ["pg_isready"] } },
              livenessProbe: { exec: { command: ["pg_isready"] } },
            },
          ],
        },
      },
    },
  });
  docs.push({
    apiVersion: "policy/v1",
    kind: "PodDisruptionBudget",
    metadata: { name: "postgres-pdb", namespace },
    spec: { minAvailable: 1, selector: { matchLabels: { app: "postgres" } } },
  });

  docs.push({
    apiVersion: "networking.k8s.io/v1",
    kind: "Ingress",
    metadata: { name: "awap-ingress", namespace },
    spec: {
      rules: [
        {
          host: expectation.host,
          http: {
            paths: [
              {
                path: "/api",
                pathType: "Prefix",
                backend: { service: { name: "awap-backend", port: { number: 8080 } } },
              },
              {
                path: "/",
                pathType: "Prefix",
                backend: { service: { name: "awap-frontend", port: { number: 3000 } } },
              },
            ],
          },
        },
      ],
      tls: [{ hosts: [expectation.host], secretName: expectation.tlsSecret }],
    },
  });

  for (const [name, key] of [
    ["awap-backend", "backend"],
    ["awap-frontend", "frontend"],
    ["awap-ai-layer", "ai"],
  ]) {
    docs.push({
      apiVersion: "autoscaling/v2",
      kind: "HorizontalPodAutoscaler",
      metadata: { name, namespace },
      spec: {
        scaleTargetRef: { apiVersion: "apps/v1", kind: "Deployment", name },
        minReplicas: expectation.hpa[key][0],
        maxReplicas: expectation.hpa[key][1],
        behavior: {
          scaleUp: { policies: [{ type: "Pods", value: 1, periodSeconds: 30 }] },
          scaleDown: {
            stabilizationWindowSeconds: 300,
            policies: [{ type: "Pods", value: 1, periodSeconds: 60 }],
          },
        },
      },
    });
  }

  docs.push({
    apiVersion: "v1",
    kind: "ConfigMap",
    metadata: { name: "awap-feature-flags", namespace },
    data: { ENVIRONMENT: env, FEATURE_AI_STEPS: expectation.featureAi },
  });

  for (const name of ["awap-backend-pdb", "awap-frontend-pdb", "awap-ai-layer-pdb"]) {
    docs.push({
      apiVersion: "policy/v1",
      kind: "PodDisruptionBudget",
      metadata: { name, namespace },
      spec: { minAvailable: expectation.pdbMinAvailable },
    });
  }

  docs.push({
    apiVersion: "external-secrets.io/v1",
    kind: "SecretStore",
    metadata: { name: "awap-vault", namespace },
    spec: {},
  });
  docs.push({
    apiVersion: "external-secrets.io/v1",
    kind: "ExternalSecret",
    metadata: { name: "awap-backend-secrets", namespace },
    spec: {
      data: ["db-url", "db-user", "db-password", "jwt-secret", "minio-access-key", "minio-secret-key"].map(
        (key) => ({
          secretKey: key,
          remoteRef: { key: `awap-${env}/backend`, property: key },
        }),
      ),
    },
  });
  docs.push({
    apiVersion: "external-secrets.io/v1",
    kind: "ExternalSecret",
    metadata: { name: "awap-infra-secrets", namespace },
    spec: {
      data: ["minio-root-user", "minio-root-password"].map((key) => ({
        secretKey: key,
        remoteRef: { key: `awap-${env}/infra`, property: key },
      })),
    },
  });
  docs.push({
    apiVersion: "external-secrets.io/v1",
    kind: "ExternalSecret",
    metadata: { name: "awap-dr-secrets", namespace },
    spec: {
      data: ["minio-endpoint", "minio-access-key", "minio-secret-key"].map((key) => ({
        secretKey: key,
        remoteRef: { key: `awap-${env}/dr`, property: key },
      })),
    },
  });
  docs.push({
    apiVersion: "external-secrets.io/v1",
    kind: "ExternalSecret",
    metadata: { name: "awap-backups-secret-key", namespace },
    spec: {
      data: [
        {
          secretKey: "encryption-key",
          remoteRef: { key: `awap-${env}/backups`, property: "encryption-key" },
        },
      ],
    },
  });

  return docs;
}

function devDocs() {
  return docsForEnv("dev");
}

function mutateDev(mutator) {
  const docs = devDocs();
  mutator(docs);
  return validateOverlay("dev", render(docs));
}

test("parseDocuments returns every YAML document", () => {
  assert.equal(parseDocuments(render(devDocs())).length, devDocs().length);
});

test("dev overlay fixture passes validation", () => {
  const result = validateOverlay("dev", render(devDocs()));
  assert.deepEqual(result.errors, []);
});

test("a production host in the dev overlay is rejected", () => {
  const result = mutateDev((docs) => {
    find(docs, "Ingress", "awap-ingress").spec.rules[0].host = "awap.example.com";
  });
  assert.ok(result.errors.some((error) => error.includes("ingress host")));
});

test("the AI layer must not be exposed through the ingress", () => {
  const result = mutateDev((docs) => {
    find(docs, "Ingress", "awap-ingress").spec.rules[0].http.paths.push({
      path: "/ai",
      pathType: "Prefix",
      backend: { service: { name: "awap-ai-layer", port: { number: 8000 } } },
    });
  });
  assert.ok(result.errors.some((error) => error.includes("exposes /ai")));
});

test("the ingress must not expose actuator metrics (#409)", () => {
  const result = mutateDev((docs) => {
    find(docs, "Ingress", "awap-ingress").spec.rules[0].http.paths.push({
      path: "/actuator/prometheus",
      pathType: "Prefix",
      backend: { service: { name: "awap-backend", port: { number: 8080 } } },
    });
  });
  assert.ok(result.errors.some((error) => error.includes("exposes /actuator")));
});

test("a deployment without a readiness probe is rejected", () => {
  const result = mutateDev((docs) => {
    delete find(docs, "Deployment", "awap-backend").spec.template.spec.containers[0]
      .readinessProbe;
  });
  assert.ok(result.errors.some((error) => error.includes("readinessProbe")));
});

test("a root or writable container is rejected", () => {
  const result = mutateDev((docs) => {
    const podSpec = find(docs, "Deployment", "awap-frontend").spec.template.spec;
    podSpec.securityContext.runAsNonRoot = false;
    podSpec.containers[0].securityContext.readOnlyRootFilesystem = false;
    podSpec.containers[0].securityContext.capabilities.drop = ["NET_BIND_SERVICE"];
  });
  assert.ok(result.errors.some((error) => error.includes("runAsNonRoot")));
  assert.ok(result.errors.some((error) => error.includes("readOnlyRootFilesystem")));
  assert.ok(result.errors.some((error) => error.includes("drop ALL")));
});

test("a mutable or wrong image tag is rejected", () => {
  const result = mutateDev((docs) => {
    find(docs, "Deployment", "awap-frontend").spec.template.spec.containers[0].image =
      "ghcr.io/awap-platform/awap-frontend:latest";
    find(docs, "Deployment", "awap-ai-layer").spec.template.spec.containers[0].image =
      "ghcr.io/awap-platform/awap-ai-layer:prod";
  });
  assert.ok(result.errors.some((error) => error.includes("awap-frontend image")));
  assert.ok(result.errors.some((error) => error.includes("awap-ai-layer image")));
});

test("digest-only mode rejects environment tags and accepts a pinned digest", () => {
  const tagged = validateOverlay("dev", render(devDocs()), { requireDigest: true });
  assert.ok(tagged.errors.some((error) => error.includes("must be pinned")));

  const docs = devDocs();
  const digest = `sha256:${"a".repeat(64)}`;
  find(docs, "Deployment", "awap-backend").spec.template.spec.containers[0].image =
    `ghcr.io/awap-platform/awap-backend@${digest}`;
  find(docs, "Deployment", "awap-frontend").spec.template.spec.containers[0].image =
    `ghcr.io/awap-platform/awap-frontend@${digest}`;
  find(docs, "Deployment", "awap-ai-layer").spec.template.spec.containers[0].image =
    `ghcr.io/awap-platform/awap-ai-layer@${digest}`;
  assert.deepEqual(validateOverlay("dev", render(docs), { requireDigest: true }).errors, []);
});

test("isImmutableImage accepts only the environment tag or a matching digest", () => {
  const name = "ghcr.io/awap-platform/awap-backend";
  assert.equal(isImmutableImage(`${name}:dev`, name, "dev"), true);
  assert.equal(isImmutableImage(`${name}@sha256:${"b".repeat(64)}`, name, "dev"), true);
  assert.equal(isImmutableImage(`${name}:latest`, name, "dev"), false);
  assert.equal(isImmutableImage(`${name}:prod`, name, "dev"), false);
  assert.equal(isImmutableImage("ghcr.io/other/backend:dev", name, "dev"), false);
  assert.equal(isImmutableImage(undefined, name, "dev"), false);
});

test("a Deployment with both replicas and an HPA is rejected", () => {
  const result = mutateDev((docs) => {
    find(docs, "Deployment", "awap-backend").spec.replicas = 5;
  });
  assert.ok(result.errors.some((error) => error.includes("spec.replicas")));
  assert.ok(result.errors.some((error) => error.includes("HPA must be the only owner")));
});

test("missing requests, HPA behavior and PDBs are rejected", () => {
  const result = mutateDev((docs) => {
    find(docs, "Deployment", "awap-backend").spec.template.spec.containers[0].resources = {};
    find(docs, "HorizontalPodAutoscaler", "awap-backend").spec.behavior = {};
    const index = docs.findIndex(
      (doc) => doc.kind === "PodDisruptionBudget" && doc.metadata?.name === "awap-ai-layer-pdb",
    );
    docs.splice(index, 1);
  });
  assert.ok(result.errors.some((error) => error.includes("missing CPU/memory requests")));
  assert.ok(result.errors.some((error) => error.includes("missing scaleUp behavior")));
  assert.ok(result.errors.some((error) => error.includes("awap-ai-layer-pdb")));
});

test("wrong HPA bounds are rejected", () => {
  const result = mutateDev((docs) => {
    find(docs, "HorizontalPodAutoscaler", "awap-backend").spec.maxReplicas = 99;
  });
  assert.ok(result.errors.some((error) => error.includes("awap-backend HPA")));
});

test("a Service without a matching NetworkPolicy is rejected", () => {
  const result = mutateDev((docs) => {
    const index = docs.findIndex(
      (doc) => doc.kind === "NetworkPolicy" && doc.metadata?.name === "awap-frontend-ingress",
    );
    docs.splice(index, 1);
  });
  assert.ok(result.errors.some((error) => error.includes("no matching NetworkPolicy")));
});

test("missing ServiceAccount, lifecycle drain and /tmp mount are rejected", () => {
  const result = mutateDev((docs) => {
    const podSpec = find(docs, "Deployment", "awap-ai-layer").spec.template.spec;
    podSpec.serviceAccountName = "default";
    podSpec.terminationGracePeriodSeconds = 0;
    podSpec.containers[0].lifecycle = {};
    podSpec.containers[0].volumeMounts = [];
    const index = docs.findIndex(
      (doc) => doc.kind === "ServiceAccount" && doc.metadata?.name === "awap-ai-layer",
    );
    docs.splice(index, 1);
  });
  assert.ok(result.errors.some((error) => error.includes("dedicated ServiceAccount")));
  assert.ok(result.errors.some((error) => error.includes("terminationGracePeriodSeconds")));
  assert.ok(result.errors.some((error) => error.includes("preStop")));
  assert.ok(result.errors.some((error) => error.includes("writable /tmp")));
});

test("a namespace without the restricted Pod Security labels is rejected", () => {
  const result = mutateDev((docs) => {
    delete find(docs, "Namespace", "awap-dev").metadata.labels[
      "pod-security.kubernetes.io/enforce"
    ];
  });
  assert.ok(result.errors.some((error) => error.includes("pod-security.kubernetes.io/enforce")));
});

test("a resource in the wrong namespace is rejected", () => {
  const result = mutateDev((docs) => {
    find(docs, "Deployment", "awap-ai-layer").metadata.namespace = "awap-prod";
  });
  assert.ok(result.errors.some((error) => error.includes("namespace awap-prod")));
});

test("the ApplicationSet covers every environment with its own path", () => {
  const elements = applicationSetElements();
  assert.deepEqual(
    elements.map((element) => element.env),
    ENVIRONMENTS,
  );
  assert.deepEqual(
    elements.map((element) => element.path),
    ENVIRONMENTS.map((env) => `infra/k8s/overlays/${env}`),
  );
  assert.deepEqual(
    elements.map((element) => element.namespace),
    ["awap-dev", "awap-staging", "awap-prod", "awap-dr"],
  );
});

test("main fails when kustomize cannot render or kubeconform fails", () => {
  const renderFailure = () => ({ status: 1, stdout: "", stderr: "boom" });
  assert.equal(main([], process.cwd(), renderFailure, () => {}), 1);

  const renderFor = (command, args) => {
    if (command === "kubeconform") {
      return { status: 1, stdout: "", stderr: "invalid" };
    }
    const env = args[1].split("/").pop();
    return { status: 0, stdout: render(docsForEnv(env)), stderr: "" };
  };
  assert.equal(main(["--kubeconform"], process.cwd(), renderFor, () => {}), 1);
});

test("main passes when every overlay renders and validates", () => {
  const exec = (command, args) => {
    if (command === "kubeconform") {
      return { status: 0, stdout: "", stderr: "" };
    }
    const env = args[1].split("/").pop();
    return { status: 0, stdout: render(docsForEnv(env)), stderr: "" };
  };
  assert.equal(main(["--kubeconform"], process.cwd(), exec, () => {}), 0);
});

test("--require-digest is forwarded to the validator", () => {
  const exec = (command, args) => {
    const env = args[1].split("/").pop();
    return { status: 0, stdout: render(docsForEnv(env)), stderr: "" };
  };
  assert.equal(main(["--require-digest"], process.cwd(), exec, () => {}), 1);
});

test("kind mode creates the namespace before the server dry run", () => {
  const calls = [];
  const exec = (command, args) => {
    calls.push(args);
    if (command === "kubectl" && args[0] === "apply") {
      return { status: 0, stdout: "", stderr: "" };
    }
    const env = args[1].split("/").pop();
    return { status: 0, stdout: render(docsForEnv(env)), stderr: "" };
  };
  assert.equal(main(["--kind"], process.cwd(), exec, () => {}), 0);
  assert.ok(calls.some((args) => args[0] === "apply" && args[1] === "-f"));
  assert.ok(calls.some((args) => args[0] === "apply" && args[1] === "--dry-run=server"));
});

test("a failed kind namespace creation fails the run", () => {
  const exec = (command, args) => {
    if (command === "kubectl" && args[0] === "apply" && args[1] === "-f") {
      return { status: 1, stdout: "", stderr: "forbidden" };
    }
    if (command === "kubectl" && args[0] === "apply") {
      return { status: 0, stdout: "", stderr: "" };
    }
    const env = args[1].split("/").pop();
    return { status: 0, stdout: render(docsForEnv(env)), stderr: "" };
  };
  assert.equal(main(["--kind"], process.cwd(), exec, () => {}), 1);
});

test("a dependency endpoint that points at a missing Service is rejected", () => {
  const result = mutateDev((docs) => {
    const index = docs.findIndex(
      (doc) => doc.kind === "Service" && doc.metadata?.name === "postgres",
    );
    docs.splice(index, 1);
  });
  assert.ok(result.errors.some((error) => error.includes("Service postgres that is not defined")));
});

test("a managed placeholder externalName is rejected", () => {
  const docs = docsForEnv("staging");
  find(docs, "Service", "postgres").spec.externalName = "managed.invalid";
  const result = validateOverlay("staging", render(docs));
  assert.ok(result.errors.some((error) => error.includes("placeholder externalName")));
});

test("a managed externalName from the wrong environment is rejected", () => {
  const docs = docsForEnv("prod");
  find(docs, "Service", "kafka").spec.externalName = "kafka.managed.staging.example";
  const result = validateOverlay("prod", render(docs));
  assert.ok(result.errors.some((error) => error.includes("not prod-specific")));
});

test("a DR overlay pointing at prod endpoints or sharing prod secret keys is rejected", () => {
  const docs = docsForEnv("dr");
  find(docs, "Service", "postgres").spec.externalName = "postgres.managed.prod.awap.example";
  const secret = find(docs, "ExternalSecret", "awap-backend-secrets");
  secret.spec.data[0].remoteRef.key = "awap-prod/backend";
  const result = validateOverlay("dr", render(docs));
  assert.ok(result.errors.some((error) => error.includes("not dr-specific")));
  assert.ok(result.errors.some((error) => error.includes("awap-dr Vault path")));
});

test("a StatefulSet without a PDB or probes is rejected", () => {
  const result = mutateDev((docs) => {
    const index = docs.findIndex(
      (doc) => doc.kind === "PodDisruptionBudget" && doc.metadata?.name === "postgres-pdb",
    );
    docs.splice(index, 1);
    delete find(docs, "StatefulSet", "postgres").spec.template.spec.containers[0].readinessProbe;
  });
  assert.ok(
    result.errors.some((error) => error.includes("StatefulSet postgres has no PodDisruptionBudget")),
  );
  assert.ok(
    result.errors.some((error) =>
      error.includes("StatefulSet postgres container postgres is missing probes"),
    ),
  );
});

test("overlay drift in the dependency endpoint keys is detected", () => {
  const docs = {
    dev: docsForEnv("dev"),
    staging: docsForEnv("staging"),
    prod: docsForEnv("prod"),
    dr: docsForEnv("dr"),
  };
  delete find(docs.staging, "ConfigMap", "awap-dependency-endpoints").data.VAULT_ADDR;
  find(docs.dev, "ConfigMap", "awap-dependency-endpoints").data.EXTRA_ENDPOINT =
    "http://extra:9000";
  const errors = validateOverlayDrift(docs);
  assert.ok(
    errors.some((error) => error.includes("staging is missing dependency endpoint VAULT_ADDR")),
  );
  assert.ok(
    errors.some((error) =>
      error.includes("dev defines dependency endpoint EXTRA_ENDPOINT that the contract does not"),
    ),
  );
});

test("endpointHost understands JDBC, scheme and host:port values", () => {
  assert.equal(endpointHost("jdbc:postgresql://postgres:5432/awap"), "postgres");
  assert.equal(endpointHost("redis://redis:6379/0"), "redis");
  assert.equal(endpointHost("kafka:9092"), "kafka");
  assert.equal(endpointHost("not a url"), null);
  assert.equal(endpointHost(""), null);
});

test("the dependency endpoint key list is stable", () => {
  assert.deepEqual([...DEPENDENCY_ENDPOINT_KEYS], [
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
});
