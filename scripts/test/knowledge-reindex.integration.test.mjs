// Integration test for the `embedding` -> `lexical_vector` migration (issue #542).
//
// Everything here talks to a real OpenSearch: the old index has the legacy `embedding` field, the
// new index gets the versioned template, and the assertions read the cluster back (alias target,
// document count, mapping and a kNN query). It runs only when OPENSEARCH_URL is set, so the
// dependency-free unit suite stays fast; the `End-to-End Tests` job points it at the Compose stack.
//
// Run locally:
//   docker run -d --name awap-os -p 9201:9200 -e discovery.type=single-node \
//     -e DISABLE_SECURITY_PLUGIN=true -e DISABLE_INSTALL_DEMO_CONFIG=true \
//     opensearchproject/opensearch:2.19.8
//   OPENSEARCH_URL=http://localhost:9201 node --test scripts/test/knowledge-reindex.integration.test.mjs

import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import process from "node:process";
import { fileURLToPath } from "node:url";
import { after, before, test } from "node:test";

import { main } from "../knowledge-reindex.mjs";

const ENDPOINT = process.env.OPENSEARCH_URL ?? "";
// CI keeps the evidence as an artifact; a local run uses a temp directory and removes it.
const EVIDENCE_DIR = process.env.KNOWLEDGE_EVIDENCE_DIR ?? "";
const RUN = `mig${Date.now().toString(36)}`;
const OLD_INDEX = `awap-knowledge-${RUN}-old`;
const NEW_INDEX = `awap-knowledge-${RUN}-new`;
const ALIAS = `awap-knowledge-${RUN}`;
const DIMENSIONS = 256;
const DOCUMENTS = 3;
const HERE = dirname(fileURLToPath(import.meta.url));
const TEMPLATE = join(
  HERE,
  "../../backend/common/src/main/resources/opensearch/awap-knowledge-index-template.json",
);

/** The pre-rename mapping: identical to the template except for the vector field name. */
const LEGACY_MAPPING = {
  dynamic: "strict",
  properties: {
    tenantId: { type: "keyword" },
    fileId: { type: "keyword" },
    title: { type: "text" },
    format: { type: "keyword" },
    version: { type: "integer" },
    chunkIndex: { type: "integer" },
    content: { type: "text" },
    embedding: {
      type: "knn_vector",
      dimension: DIMENSIONS,
      method: {
        name: "hnsw",
        space_type: "cosinesimil",
        engine: "lucene",
        parameters: { ef_construction: 128, m: 16 },
      },
    },
    vectorizerId: { type: "keyword" },
    vectorizerVersion: { type: "keyword" },
  },
};

function vector(seed) {
  return Array.from({ length: DIMENSIONS }, (_, index) =>
    Math.sin((index + 1) / (seed + 3)),
  );
}

async function call(method, path, body) {
  const response = await fetch(`${ENDPOINT}${path}`, {
    method,
    headers: { "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await response.text();
  return { status: response.status, body: text ? JSON.parse(text) : {} };
}

async function aliasTargets(alias = ALIAS) {
  const response = await call("GET", `/_cat/aliases/${alias}?format=json&h=index`);
  if (response.status === 404) {
    return [];
  }
  assert.ok(response.status < 300, `alias lookup failed with ${response.status}`);
  return (response.body ?? []).map((entry) => entry.index).sort();
}

async function deleteIndex(index) {
  await call("DELETE", `/${index}`);
}

/** Runs the CLI exactly as an operator would, returning the exit code. */
async function runMigration({ target, alias = ALIAS, evidence, dryRun = false }) {
  return main([
    "--endpoint",
    ENDPOINT,
    "--source",
    ALIAS,
    "--target",
    target,
    "--alias",
    alias,
    "--rename-field",
    "embedding:lexical_vector",
    ...(dryRun ? ["--dry-run"] : []),
    ...(evidence ? ["--evidence", evidence] : []),
  ]);
}

before(async () => {
  if (!ENDPOINT) {
    return;
  }
  // The template is versioned in source and applied by the backend at startup. Rendering it here
  // keeps the test independent of whether the application has booted, and makes the new index get
  // the real mapping (analyzers, knn settings) instead of a hand-written copy.
  const template = JSON.parse(
    readFileSync(TEMPLATE, "utf8")
      .replaceAll("__SHARDS__", "1")
      .replaceAll("__REPLICAS__", "0")
      .replaceAll("__DIMENSIONS__", String(DIMENSIONS)),
  );
  const applied = await call("PUT", "/_index_template/awap-knowledge-template", template);
  assert.ok(applied.status < 300, `template apply failed with ${applied.status}`);

  await deleteIndex(OLD_INDEX);
  const created = await call("PUT", `/${OLD_INDEX}`, {
    mappings: LEGACY_MAPPING,
    settings: { number_of_shards: 1, number_of_replicas: 0, "index.knn": true },
  });
  assert.equal(created.status, 200, `old index creation failed with ${created.status}`);

  for (let index = 0; index < DOCUMENTS; index += 1) {
    const indexed = await call("POST", `/${OLD_INDEX}/_doc/${index}?refresh=true`, {
      tenantId: "tenant-a",
      fileId: `file-${index}`,
      title: `Policy ${index}`,
      format: "PDF",
      version: 1,
      chunkIndex: index,
      content: `Annual leave policy paragraph ${index}`,
      embedding: vector(index),
      vectorizerId: "hashing",
      vectorizerVersion: "v1",
    });
    assert.equal(indexed.status, 201, `document ${index} failed with ${indexed.status}`);
  }
  const aliased = await call("POST", `/${OLD_INDEX}/_alias/${ALIAS}`);
  assert.ok(aliased.status < 300, `alias add failed with ${aliased.status}`);
});

after(async () => {
  if (!ENDPOINT) {
    return;
  }
  await deleteIndex(NEW_INDEX);
  await deleteIndex(OLD_INDEX);
});

test("a dry run prints the plan and mutates nothing", { skip: !ENDPOINT }, async () => {
  const before = await aliasTargets();

  const code = await runMigration({ target: NEW_INDEX, dryRun: true });

  assert.equal(code, 0);
  assert.deepEqual(await aliasTargets(), before);
  const created = await call("HEAD", `/${NEW_INDEX}`);
  assert.equal(created.status, 404, "a dry run must not create the target index");
});

test(
  "the migration renames the vector field, switches the alias and keeps every document",
  { skip: !ENDPOINT },
  async () => {
    const directory = EVIDENCE_DIR
      ? (mkdirSync(EVIDENCE_DIR, { recursive: true }), EVIDENCE_DIR)
      : mkdtempSync(join(tmpdir(), "knowledge-evidence-"));
    const evidencePath = join(directory, "knowledge-lexical-vector-evidence.json");
    try {
      const code = await runMigration({ target: NEW_INDEX, evidence: evidencePath });
      assert.equal(code, 0);

      assert.deepEqual(await aliasTargets(), [NEW_INDEX]);

      const mapping = await call("GET", `/${NEW_INDEX}/_mapping`);
      const properties = mapping.body[NEW_INDEX].mappings.properties;
      assert.ok(properties.lexical_vector, "the new index must carry lexical_vector");
      assert.equal(properties.embedding, undefined, "the legacy field must be gone");

      const count = await call("GET", `/${NEW_INDEX}/_count`);
      assert.equal(count.body.count, DOCUMENTS);

      const evidence = JSON.parse(readFileSync(evidencePath, "utf8"));
      assert.equal(evidence.alias, ALIAS);
      assert.equal(evidence.targetIndex, NEW_INDEX);
      assert.deepEqual(evidence.aliasTargets, [NEW_INDEX]);
      assert.equal(evidence.documentCount, DOCUMENTS);
      assert.equal(evidence.failures, 0);
      assert.ok(evidence.fields.includes("lexical_vector"));
      assert.ok(!evidence.fields.includes("embedding"));
    } finally {
      if (!EVIDENCE_DIR) {
        rmSync(directory, { recursive: true, force: true });
      }
    }
  },
);

test("kNN search on lexical_vector through the alias returns the documents", { skip: !ENDPOINT }, async () => {
  const response = await call("POST", `/${ALIAS}/_search`, {
    size: DOCUMENTS,
    query: {
      knn: {
        lexical_vector: { vector: vector(0), k: DOCUMENTS },
      },
    },
  });

  assert.equal(response.status, 200, `knn search failed: ${JSON.stringify(response.body)}`);
  assert.equal(response.body.hits.hits.length, DOCUMENTS);
  // The tenant filter is what keeps a search tenant-scoped after the migration.
  const filtered = await call("POST", `/${ALIAS}/_search`, {
    query: {
      bool: {
        filter: [{ term: { tenantId: "tenant-a" } }],
        must: [{ knn: { lexical_vector: { vector: vector(1), k: DOCUMENTS } } }],
      },
    },
  });
  assert.equal(filtered.body.hits.hits.length, DOCUMENTS);
});

test(
  "a failing reindex leaves the alias on the old index",
  { skip: !ENDPOINT },
  async () => {
    // A second target whose mapping rejects the document: `dynamic: strict` plus an unexpected field.
    const broken = `awap-knowledge-${RUN}-broken`;
    await deleteIndex(broken);
    const created = await call("PUT", `/${broken}`, {
      mappings: { dynamic: "strict", properties: { tenantId: { type: "keyword" } } },
      settings: { number_of_shards: 1, number_of_replicas: 0 },
    });
    assert.equal(created.status, 200);

    const targetsBefore = await aliasTargets();
    const code = await runMigration({ target: broken });

    assert.equal(code, 1, "a reindex with failures must exit non-zero");
    assert.deepEqual(await aliasTargets(), targetsBefore, "the alias must not move");
    const count = await call("GET", `/${broken}/_count`);
    assert.equal(count.body.count, 0, "no document may reach the broken target");
    await deleteIndex(broken);
  },
);

test("rollback switches the alias back and lexical search still works", { skip: !ENDPOINT }, async () => {
  // The documented rollback: point the alias back at the index the runbook keeps for the window.
  const switched = await call("POST", "/_aliases", {
    actions: [
      { remove: { index: NEW_INDEX, alias: ALIAS } },
      { add: { index: OLD_INDEX, alias: ALIAS } },
    ],
  });
  assert.ok(switched.status < 300);

  assert.deepEqual(await aliasTargets(), [OLD_INDEX]);
  const lexical = await call("POST", `/${ALIAS}/_search`, {
    query: { match: { content: "leave policy" } },
  });
  assert.equal(lexical.status, 200);
  assert.equal(lexical.body.hits.hits.length, DOCUMENTS);
});
