import assert from "node:assert/strict";
import process from "node:process";
import { test } from "node:test";
import {
  applyReindex,
  assertEndpointAllowed,
  buildAliasAdd,
  buildAliasSwitch,
  buildCreateIndex,
  buildReindex,
  collectEvidence,
  main,
  parseRenameField,
  planReindex,
  resolveAliasIndices,
} from "../knowledge-reindex.mjs";

function recorder() {
  const calls = [];
  return {
    calls,
    request: async (request) => {
      calls.push(request);
      return { failures: 0 };
    },
  };
}

test("the reindex and alias-switch payloads match OpenSearch", () => {
  assert.deepEqual(buildCreateIndex("awap-knowledge-2026"), {
    method: "PUT",
    path: "/awap-knowledge-2026",
    body: {},
  });
  assert.deepEqual(buildReindex("awap-knowledge", "awap-knowledge-2026"), {
    method: "POST",
    path: "/_reindex?wait_for_completion=true&refresh=true",
    body: {
      source: { index: "awap-knowledge" },
      dest: { index: "awap-knowledge-2026" },
    },
  });
  assert.deepEqual(
    buildAliasSwitch(["awap-knowledge-a", "awap-knowledge-b"], "awap-knowledge-2026", "awap-knowledge"),
    {
      method: "POST",
      path: "/_aliases",
      body: {
        actions: [
          { remove: { index: "awap-knowledge-a", alias: "awap-knowledge" } },
          { remove: { index: "awap-knowledge-b", alias: "awap-knowledge" } },
          { add: { index: "awap-knowledge-2026", alias: "awap-knowledge" } },
        ],
      },
    },
  );
  assert.deepEqual(buildAliasAdd("awap-knowledge-2026", "awap-knowledge"), {
    method: "POST",
    path: "/awap-knowledge-2026/_alias/awap-knowledge",
    body: {},
  });
});

test("a successful reindex creates, reindexes, resolves the alias, then switches it", async () => {
  const calls = [];
  const request = async (call) => {
    calls.push(call);
    if (call.path.startsWith("/_cat/aliases/")) {
      return [{ index: "awap-knowledge-1" }, { index: "awap-knowledge-0" }];
    }
    return { failures: 0 };
  };

  const result = await applyReindex({
    request,
    sourceIndex: "awap-knowledge-1",
    targetIndex: "awap-knowledge-2",
  });

  assert.deepEqual(
    calls.map((call) => `${call.method} ${call.path}`),
    [
      "PUT /awap-knowledge-2",
      "POST /_reindex?wait_for_completion=true&refresh=true",
      "GET /_cat/aliases/awap-knowledge?format=json&h=index",
      "POST /_aliases",
    ],
  );
  // `remove` names the concrete indices, never the alias itself.
  assert.deepEqual(calls.at(-1).body.actions, [
    { remove: { index: "awap-knowledge-0", alias: "awap-knowledge" } },
    { remove: { index: "awap-knowledge-1", alias: "awap-knowledge" } },
    { add: { index: "awap-knowledge-2", alias: "awap-knowledge" } },
  ]);
  assert.deepEqual(result, { targetIndex: "awap-knowledge-2", alias: "awap-knowledge", failures: 0 });
});

test("a reindex failure leaves the alias untouched", async () => {
  const calls = [];
  const request = async (call) => {
    calls.push(call);
    if (call.path.startsWith("/_reindex")) {
      return { failures: 2 };
    }
    return {};
  };

  await assert.rejects(
    () =>
      applyReindex({
        request,
        sourceIndex: "awap-knowledge-1",
        targetIndex: "awap-knowledge-2",
      }),
    /old alias is unchanged/,
  );

  assert.equal(calls.length, 2);
  assert.ok(!calls.some((call) => call.path === "/_aliases"));
});

test("a request error before the switch also leaves the alias untouched", async () => {
  const calls = [];
  const request = async (call) => {
    calls.push(call);
    if (call.path === "/awap-knowledge-2") {
      throw new Error("create failed");
    }
    return {};
  };

  await assert.rejects(
    () =>
      applyReindex({
        request,
        sourceIndex: "awap-knowledge-1",
        targetIndex: "awap-knowledge-2",
      }),
    /create failed/,
  );

  assert.equal(calls.length, 1);
});

test("resolveAliasIndices de-duplicates and sorts the concrete indices", async () => {
  const seen = [];
  const request = async (call) => {
    seen.push(call);
    return [{ index: "b" }, { index: "a" }, { index: "b" }];
  };

  assert.deepEqual(await resolveAliasIndices(request, "awap-knowledge"), ["a", "b"]);
  assert.equal(seen[0].path, "/_cat/aliases/awap-knowledge?format=json&h=index");
  assert.deepEqual(await resolveAliasIndices(async () => undefined, "missing"), []);
});

test("a first-time alias is added to the new index", async () => {
  const { calls, request } = recorder();

  await applyReindex({
    request,
    sourceIndex: "awap-knowledge-1",
    targetIndex: "awap-knowledge-2",
    existingAlias: false,
  });

  assert.equal(calls.at(-1).path, "/awap-knowledge-2/_alias/awap-knowledge");
});

test("the reindex payload renames the vector field when the mapping changed", () => {
  const request = buildReindex("awap-knowledge", "awap-knowledge-2026", {
    renameField: { from: "embedding", to: "lexical_vector" },
  });

  assert.deepEqual(request.body.script, {
    lang: "painless",
    source:
      "if (ctx._source.containsKey('embedding')) " +
      "{ ctx._source.lexical_vector = ctx._source.remove('embedding'); }",
  });
});

test("--rename-field requires a from:to pair", () => {
  assert.equal(parseRenameField(undefined), undefined);
  assert.equal(parseRenameField(""), undefined);
  assert.deepEqual(parseRenameField("embedding:lexical_vector"), {
    from: "embedding",
    to: "lexical_vector",
  });
  assert.deepEqual(parseRenameField(" embedding : lexical_vector "), {
    from: "embedding",
    to: "lexical_vector",
  });
  assert.throws(() => parseRenameField("embedding"), /expects "from:to"/);
  assert.throws(() => parseRenameField("embedding:"), /expects "from:to"/);
  assert.throws(() => parseRenameField(":lexical_vector"), /expects "from:to"/);
});

test("the plan is the exact ordered request list the run sends", () => {
  const plan = planReindex({
    sourceIndex: "awap-knowledge",
    targetIndex: "awap-knowledge-2026",
    renameField: { from: "embedding", to: "lexical_vector" },
  });

  assert.deepEqual(
    plan.map((request) => `${request.method} ${request.path}`),
    [
      "PUT /awap-knowledge-2026",
      "POST /_reindex?wait_for_completion=true&refresh=true",
      "POST /_aliases",
    ],
  );
  assert.ok(plan[1].body.script);

  const firstTime = planReindex({
    sourceIndex: "awap-knowledge",
    targetIndex: "awap-knowledge-2026",
    existingAlias: false,
  });
  assert.equal(firstTime.at(-1).path, "/awap-knowledge-2026/_alias/awap-knowledge");
});

test("a non-local endpoint is refused unless --allow-remote is passed", () => {
  assert.equal(assertEndpointAllowed("http://localhost:9200"), "localhost");
  assert.equal(assertEndpointAllowed("http://127.0.0.1:9200"), "127.0.0.1");
  assert.equal(assertEndpointAllowed("http://opensearch:9200"), "opensearch");
  assert.equal(
    assertEndpointAllowed("https://search.prod.example.com", { allowRemote: true }),
    "search.prod.example.com",
  );
  assert.throws(
    () => assertEndpointAllowed("https://search.prod.example.com"),
    /Refusing to reindex search\.prod\.example\.com: pass --allow-remote/,
  );
  assert.throws(() => assertEndpointAllowed("not a url"), /is not a valid URL/);
});

test("the dry run prints the plan and sends nothing", async () => {
  const calls = [];
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (...args) => {
    calls.push(args);
    return { ok: true, json: async () => ({}) };
  };
  const lines = [];
  const originalLog = console.log;
  console.log = (line) => lines.push(String(line));
  try {
    const code = await main([
      "--source",
      "awap-knowledge",
      "--target",
      "awap-knowledge-2026",
      "--rename-field",
      "embedding:lexical_vector",
      "--dry-run",
    ]);

    assert.equal(code, 0);
    assert.equal(calls.length, 0);
    const printed = JSON.parse(lines.join("\n"));
    assert.equal(printed.dryRun, true);
    assert.equal(printed.requests.length, 3);
    assert.deepEqual(printed.requests[1].body.script.lang, "painless");
  } finally {
    globalThis.fetch = originalFetch;
    console.log = originalLog;
  }
});

test("a missing source or an unsafe endpoint exits 2 without touching the cluster", async () => {
  const errors = [];
  const originalError = console.error;
  console.error = (line) => errors.push(String(line));
  try {
    assert.equal(await main(["--target", "awap-knowledge-2026"]), 2);
    assert.match(errors.join("\n"), /Usage: knowledge-reindex\.mjs/);

    errors.length = 0;
    assert.equal(
      await main([
        "--source",
        "awap-knowledge",
        "--target",
        "awap-knowledge-2026",
        "--endpoint",
        "https://search.prod.example.com",
      ]),
      2,
    );
    assert.match(errors.join("\n"), /Refusing to reindex/);

    errors.length = 0;
    assert.equal(
      await main([
        "--source",
        "awap-knowledge",
        "--target",
        "awap-knowledge-2026",
        "--rename-field",
        "embedding",
      ]),
      2,
    );
    assert.match(errors.join("\n"), /expects "from:to"/);
  } finally {
    console.error = originalError;
  }
});

test("a run writes the evidence document and reports the alias target", async () => {
  const { mkdtempSync, readFileSync, rmSync } = await import("node:fs");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const directory = mkdtempSync(join(tmpdir(), "reindex-evidence-"));
  const evidencePath = join(directory, "evidence.json");
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    const path = String(url).replace("http://localhost:9200", "");
    if (path === "/_reindex?wait_for_completion=true&refresh=true") {
      assert.deepEqual(JSON.parse(init.body).script.lang, "painless");
      return { ok: true, json: async () => ({ failures: 0, created: 3 }) };
    }
    if (path.startsWith("/_cat/aliases/")) {
      return { ok: true, json: async () => [{ index: "awap-knowledge-2026", alias: "awap-knowledge" }] };
    }
    if (path === "/awap-knowledge-2026/_count") {
      return { ok: true, json: async () => ({ count: 3 }) };
    }
    if (path === "/awap-knowledge-2026/_mapping") {
      return {
        ok: true,
        json: async () => ({
          "awap-knowledge-2026": {
            mappings: { properties: { lexical_vector: {}, tenantId: {}, content: {} } },
          },
        }),
      };
    }
    return { ok: true, json: async () => ({}) };
  };
  try {
    const code = await main([
      "--source",
      "awap-knowledge",
      "--target",
      "awap-knowledge-2026",
      "--rename-field",
      "embedding:lexical_vector",
      "--evidence",
      evidencePath,
    ]);

    assert.equal(code, 0);
    const evidence = JSON.parse(readFileSync(evidencePath, "utf8"));
    assert.equal(evidence.alias, "awap-knowledge");
    assert.equal(evidence.previousIndex, "awap-knowledge");
    assert.equal(evidence.targetIndex, "awap-knowledge-2026");
    assert.deepEqual(evidence.aliasTargets, ["awap-knowledge-2026"]);
    assert.equal(evidence.documentCount, 3);
    assert.deepEqual(evidence.fields, ["content", "lexical_vector", "tenantId"]);
    assert.equal(evidence.failures, 0);
    assert.ok(evidence.finishedAt >= evidence.startedAt);
  } finally {
    globalThis.fetch = originalFetch;
    rmSync(directory, { recursive: true, force: true });
  }
});

test("a failing cluster request exits 1 and writes no evidence", async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async () => ({ ok: false, status: 503, json: async () => ({}) });
  try {
    assert.equal(
      await main(["--source", "awap-knowledge", "--target", "awap-knowledge-2026"]),
      1,
    );
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("--no-alias adds the alias for a first migration and --allow-remote permits a remote host", async () => {
  const calls = [];
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    calls.push(`${init.method} ${String(url)}`);
    return { ok: true, json: async () => ({ failures: 0, count: 0 }) };
  };
  try {
    const code = await main([
      "--endpoint",
      "https://search.internal.example.com",
      "--allow-remote",
      "--source",
      "awap-knowledge-2026",
      "--target",
      "awap-knowledge-2026-12",
      "--no-alias",
    ]);

    assert.equal(code, 0);
    assert.ok(calls.includes("POST https://search.internal.example.com/awap-knowledge-2026-12/_alias/awap-knowledge"));
    assert.ok(!calls.some((call) => call.endsWith("/_aliases")));
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("the executable entry point prints usage and sets a non-zero exit code", async () => {
  const { execFile } = await import("node:child_process");
  const { fileURLToPath } = await import("node:url");
  const { promisify } = await import("node:util");
  const script = fileURLToPath(new URL("../knowledge-reindex.mjs", import.meta.url));
  const run = promisify(execFile);

  await assert.rejects(
    run(process.execPath, [script], { cwd: fileURLToPath(new URL("../..", import.meta.url)) }),
    (error) => {
      assert.equal(error.code, 2);
      assert.match(error.stderr, /Usage: knowledge-reindex\.mjs/);
      return true;
    },
  );
});

test("a reindex response without a numeric failure count is treated as a failure", async () => {
  const calls = [];
  const request = async (call) => {
    calls.push(call.path);
    if (call.path.startsWith("/_reindex")) {
      return { failures: "unknown" };
    }
    return {};
  };

  await assert.rejects(
    applyReindex({ request, sourceIndex: "a", targetIndex: "b" }),
    /Reindex finished with NaN failures; the old alias is unchanged\./,
  );
  assert.ok(!calls.includes("/_aliases"), "the alias must not move when the result is unreadable");
});

test("collectEvidence tolerates an empty alias list and a missing mapping", async () => {
  const request = async (call) => {
    if (call.path.startsWith("/_cat/aliases/")) {
      return undefined;
    }
    if (call.path.endsWith("/_count")) {
      return undefined;
    }
    return {};
  };

  const evidence = await collectEvidence(request, {
    alias: "awap-knowledge",
    previousIndex: "awap-knowledge-old",
    targetIndex: "awap-knowledge",
    failures: 0,
    startedAt: "2026-12-13T00:00:00.000Z",
    finishedAt: "2026-12-13T00:01:00.000Z",
  });

  assert.deepEqual(evidence.aliasTargets, []);
  assert.equal(evidence.documentCount, 0);
  assert.deepEqual(evidence.fields, []);
});
