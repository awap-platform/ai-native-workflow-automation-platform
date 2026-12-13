#!/usr/bin/env node
// Blue/green reindex for the awap-knowledge index (issue #293), with dry-run and evidence (#542).
//
// 1. Create a new index whose name matches the awap-knowledge* template.
// 2. Reindex the live alias into it, renaming the vector field when the mapping changed.
// 3. Switch the alias atomically only after a successful reindex.
//
// A reindex failure never touches the alias, so the old index keeps serving traffic.

import process from "node:process";
import { pathToFileURL } from "node:url";

export const DEFAULT_ALIAS = "awap-knowledge";

/**
 * Hosts the script may mutate without an explicit override. Pointing a migration at the wrong
 * cluster is the most expensive mistake this script can make, so anything else must be named.
 */
export const LOCAL_HOSTS = new Set([
  "localhost",
  "127.0.0.1",
  "::1",
  "[::1]",
  "opensearch",
  "awap-opensearch",
]);

export function buildCreateIndex(index) {
  return { method: "PUT", path: `/${index}`, body: {} };
}

/**
 * The rename script is what makes `embedding` -> `lexical_vector` possible at all: the new template
 * is `dynamic: strict`, so copying the old field name would fail every document.
 */
export function buildRenameScript(from, to) {
  return {
    lang: "painless",
    source:
      `if (ctx._source.containsKey('${from}')) ` +
      `{ ctx._source.${to} = ctx._source.remove('${from}'); }`,
  };
}

export function buildReindex(sourceIndex, targetIndex, options = {}) {
  const body = { source: { index: sourceIndex }, dest: { index: targetIndex } };
  if (options.renameField) {
    body.script = buildRenameScript(options.renameField.from, options.renameField.to);
  }
  return { method: "POST", path: "/_reindex?wait_for_completion=true&refresh=true", body };
}

/**
 * One atomic alias swap. `remove` only accepts concrete indices, so the caller resolves the indices
 * currently behind the alias first — sending the alias name itself is a 400 in a real cluster
 * (found by running the migration against OpenSearch, issue 542).
 */
export function buildAliasSwitch(oldIndexes, newIndex, alias) {
  const sources = Array.isArray(oldIndexes) ? oldIndexes : [oldIndexes];
  return {
    method: "POST",
    path: "/_aliases",
    body: {
      actions: [
        ...sources.map((index) => ({ remove: { index, alias } })),
        { add: { index: newIndex, alias } },
      ],
    },
  };
}

/** The concrete indices currently behind `alias` (empty list when the alias does not exist yet). */
export async function resolveAliasIndices(request, alias) {
  const response = await request({
    method: "GET",
    path: `/_cat/aliases/${alias}?format=json&h=index`,
  });
  const entries = Array.isArray(response) ? response : [];
  return [...new Set(entries.map((entry) => entry.index))].sort();
}

export function buildAliasAdd(index, alias) {
  return { method: "POST", path: `/${index}/_alias/${alias}`, body: {} };
}

/** `--rename-field embedding:lexical_vector` -> `{ from, to }`; undefined when not set. */
export function parseRenameField(value) {
  if (value === undefined || value === null || value === "") {
    return undefined;
  }
  const parts = String(value).split(":");
  const from = (parts[0] || "").trim();
  const to = (parts[1] || "").trim();
  if (!from || !to) {
    throw new Error('--rename-field expects "from:to" (for example embedding:lexical_vector).');
  }
  return { from, to };
}

/** The exact ordered requests a run would send; `--dry-run` prints this instead of executing it. */
export function planReindex({
  sourceIndex,
  targetIndex,
  alias = DEFAULT_ALIAS,
  existingAlias = true,
  renameField,
}) {
  const requests = [
    buildCreateIndex(targetIndex),
    buildReindex(sourceIndex, targetIndex, { renameField }),
  ];
  requests.push(
    existingAlias
      ? buildAliasSwitch(sourceIndex, targetIndex, alias)
      : buildAliasAdd(targetIndex, alias),
  );
  return requests;
}

/** Refuses to mutate a cluster that is not explicitly local, unless the caller opted in. */
export function assertEndpointAllowed(endpoint, { allowRemote = false } = {}) {
  let hostname;
  try {
    hostname = new URL(endpoint).hostname;
  } catch {
    throw new Error(`--endpoint "${endpoint}" is not a valid URL.`);
  }
  if (allowRemote || LOCAL_HOSTS.has(hostname)) {
    return hostname;
  }
  throw new Error(
    `Refusing to reindex ${hostname}: pass --allow-remote to confirm it is not production.`,
  );
}

/**
 * Runs the reindex plan. `request` receives `{ method, path, body }` and returns the parsed JSON.
 * The alias switch is the last step, so any earlier failure leaves the old alias intact.
 */
export async function applyReindex({
  request,
  sourceIndex,
  targetIndex,
  alias = DEFAULT_ALIAS,
  existingAlias = true,
  renameField,
}) {
  await request(buildCreateIndex(targetIndex));
  const result = await request(buildReindex(sourceIndex, targetIndex, { renameField }));
  const failures = Number(result?.failures ?? 0);
  if (!Number.isFinite(failures) || failures > 0) {
    throw new Error(`Reindex finished with ${failures} failures; the old alias is unchanged.`);
  }
  if (existingAlias) {
    const previousIndices = await resolveAliasIndices(request, alias);
    await request(buildAliasSwitch(previousIndices, targetIndex, alias));
  } else {
    await request(buildAliasAdd(targetIndex, alias));
  }
  return { targetIndex, alias, failures };
}

/**
 * Proves the migration instead of describing it: which index the alias resolves to, how many
 * documents survived and which mapping fields exist (so `lexical_vector` is visibly present and
 * `embedding` is gone).
 */
export async function collectEvidence(
  request,
  { alias, previousIndex, targetIndex, failures, startedAt, finishedAt = new Date().toISOString() },
) {
  const aliases = await request({
    method: "GET",
    path: `/_cat/aliases/${alias}?format=json&h=index,alias`,
  });
  const count = await request({ method: "GET", path: `/${targetIndex}/_count` });
  const mapping = await request({ method: "GET", path: `/${targetIndex}/_mapping` });
  const properties = mapping?.[targetIndex]?.mappings?.properties ?? {};
  return {
    alias,
    previousIndex,
    targetIndex,
    aliasTargets: (Array.isArray(aliases) ? aliases : []).map((entry) => entry.index).sort(),
    documentCount: Number(count?.count ?? 0),
    fields: Object.keys(properties).sort(),
    failures,
    startedAt,
    finishedAt,
  };
}

function parseArgs(argv) {
  const options = {
    endpoint: "http://localhost:9200",
    alias: DEFAULT_ALIAS,
    existingAlias: true,
    dryRun: false,
    allowRemote: false,
  };
  for (let index = 0; index < argv.length; index += 1) {
    const value = argv[index];
    if (value === "--no-alias") {
      options.existingAlias = false;
    } else if (value === "--dry-run") {
      options.dryRun = true;
    } else if (value === "--allow-remote") {
      options.allowRemote = true;
    } else if (value.startsWith("--")) {
      options[value.slice(2)] = argv[index + 1];
      index += 1;
    }
  }
  return options;
}

export async function main(argv = process.argv.slice(2)) {
  const options = parseArgs(argv);
  if (!options.source || !options.target) {
    console.error(
      "Usage: knowledge-reindex.mjs --source <index> --target <index> [--alias awap-knowledge]\n" +
        "         [--rename-field embedding:lexical_vector] [--dry-run] [--evidence <file>]\n" +
        "         [--endpoint http://localhost:9200] [--allow-remote]",
    );
    return 2;
  }
  let renameField;
  try {
    renameField = parseRenameField(options["rename-field"]);
    assertEndpointAllowed(options.endpoint, { allowRemote: options.allowRemote });
  } catch (error) {
    console.error(error.message);
    return 2;
  }
  if (options.dryRun) {
    console.log(
      JSON.stringify(
        {
          dryRun: true,
          endpoint: options.endpoint,
          alias: options.alias,
          requests: planReindex({
            sourceIndex: options.source,
            targetIndex: options.target,
            alias: options.alias,
            existingAlias: options.existingAlias,
            renameField,
          }),
        },
        null,
        2,
      ),
    );
    return 0;
  }
  const startedAt = new Date().toISOString();
  const request = async ({ method, path, body }) => {
    const response = await fetch(`${options.endpoint}${path}`, {
      method,
      headers: { "Content-Type": "application/json" },
      // GET/HEAD must not carry a body; the alias/count/mapping lookups are reads.
      ...(method === "GET" || method === "HEAD" ? {} : { body: JSON.stringify(body ?? {}) }),
    });
    if (!response.ok) {
      throw new Error(`OpenSearch ${method} ${path} returned ${response.status}.`);
    }
    return response.json().catch(() => ({}));
  };
  try {
    const result = await applyReindex({
      request,
      sourceIndex: options.source,
      targetIndex: options.target,
      alias: options.alias,
      existingAlias: options.existingAlias,
      renameField,
    });
    const evidence = await collectEvidence(request, {
      alias: options.alias,
      previousIndex: options.source,
      targetIndex: result.targetIndex,
      failures: result.failures,
      startedAt,
    });
    console.log(
      `Reindexed ${options.source} -> ${result.targetIndex}; alias ${result.alias} now points at ` +
        `${evidence.aliasTargets.join(",")} with ${evidence.documentCount} document(s).`,
    );
    if (options.evidence) {
      const { writeFileSync } = await import("node:fs");
      writeFileSync(options.evidence, `${JSON.stringify(evidence, null, 2)}\n`);
      console.log(`Evidence written to ${options.evidence}.`);
    }
    return 0;
  } catch (error) {
    console.error(error.message);
    return 1;
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().then((code) => {
    process.exitCode = code;
  });
}
