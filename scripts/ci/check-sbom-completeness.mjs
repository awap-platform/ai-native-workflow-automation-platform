#!/usr/bin/env node
// SBOM completeness gate (issue #526).
//
// The SBOM job used to prove only that `bom.json` parses. A resolver failure that drops a reactor
// module or a whole layer still produces a parseable file, so the build went green with a dependency
// that no scanner ever saw. This gate compares the merged inventory against the build itself:
//
//   node scripts/ci/check-sbom-completeness.mjs --emit sbom/expected-components.json
//   node scripts/ci/check-sbom-completeness.mjs --bom sbom/awap-sbom.cdx.json \
//     --expected sbom/expected-components.json
//
// The expected inventory is generated from `backend/pom.xml` (the reactor modules) and the
// Dockerfile `FROM` stages, never hand-maintained. Exit codes follow the shared contract:
// 0 complete, 1 a component or layer is missing, 2 the input cannot be evaluated.

import { existsSync, mkdirSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

import {
  GateInputError,
  readInput,
  readJson,
  reportUndecidable,
  requireObject,
} from "../lib/gate-exit.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");

/** Each layer is recognised by the package ecosystem its generator emits. */
export const LAYER_ECOSYSTEM = { backend: "maven", frontend: "npm", "ai-layer": "pypi" };

export const DEFAULT_DOCKERFILES = [
  "backend/Dockerfile",
  "frontend/Dockerfile",
  "ai-layer/Dockerfile",
];

export const DEFAULT_ALLOWLIST = "scripts/sbom/expected-allowlist.json";

/** The multi-stage build expects at least a builder and a runtime stage. */
export const MIN_IMAGE_STAGES = 2;

/**
 * Parses `FROM <image> [AS <stage>]` lines.
 *
 * <p>Only the stage list is parsed: the gate needs to know how many image stages exist and which are
 * named, not how the image is built.
 */
export function parseDockerfileStages(text) {
  const stages = [];
  for (const raw of text.split("\n")) {
    const line = raw.trim();
    if (!/^FROM\s+/i.test(line)) {
      continue;
    }
    const match = /^FROM\s+(?:--platform=\S+\s+)?(\S+)(?:\s+[Aa][Ss]\s+(\S+))?/.exec(line);
    if (!match) {
      continue;
    }
    stages.push({ index: stages.length, image: match[1], name: match[2] ?? null });
  }
  return stages;
}

/**
 * Reads a POM's own coordinates and its `<modules>`.
 *
 * <p>Nested blocks are stripped before the coordinates are read, so a dependency or a plugin
 * artifactId can never be mistaken for the module itself.
 */
export function parsePom(text) {
  const modules = [...text.matchAll(/<module>\s*([^<\s]+)\s*<\/module>/g)].map((match) => match[1]);
  const own = text
    .replace(/<parent>[\s\S]*?<\/parent>/g, "")
    .replace(
      /<(dependencies|dependencyManagement|build|profiles|reporting|distributionManagement|properties|modules|licenses|developers|scm|repositories|pluginRepositories|organization|issueManagement)\b[\s\S]*?<\/\1>/g,
      "",
    );
  const pick = (tag) => new RegExp(`<${tag}>\\s*([^<\\s]+)\\s*</${tag}>`).exec(own)?.[1] ?? null;
  return { groupId: pick("groupId"), artifactId: pick("artifactId"), version: pick("version"), modules };
}

/** The Maven reactor: every `<module>` of `backend/pom.xml`, with its own artifactId. */
export function reactorModules({ root = ROOT } = {}) {
  const parent = parsePom(readInput(join(root, "backend/pom.xml"), "sbom-completeness"));
  if (!parent.artifactId || parent.modules.length === 0) {
    throw new GateInputError("sbom-completeness: backend/pom.xml declares no reactor modules");
  }
  const modules = [];
  for (const entry of parent.modules) {
    const pomPath = join(root, "backend", entry, "pom.xml");
    const pom = parsePom(readInput(pomPath, "sbom-completeness"));
    if (!pom.artifactId) {
      throw new GateInputError(`sbom-completeness: ${pomPath} has no artifactId`);
    }
    const groupId = pom.groupId ?? parent.groupId;
    if (!groupId) {
      throw new GateInputError(`sbom-completeness: cannot resolve the groupId of ${pomPath}`);
    }
    modules.push({
      module: entry,
      groupId,
      artifactId: pom.artifactId,
      purlPrefix: `pkg:maven/${groupId}/${pom.artifactId}`,
    });
  }
  return modules;
}

/** The image stages of every Dockerfile, keyed by layer. */
export function imageStages({ root = ROOT, dockerfiles = DEFAULT_DOCKERFILES } = {}) {
  const stages = {};
  for (const dockerfile of dockerfiles) {
    const parsed = parseDockerfileStages(readInput(join(root, dockerfile), "sbom-completeness"));
    if (parsed.length === 0) {
      throw new GateInputError(`sbom-completeness: ${dockerfile} has no FROM stages`);
    }
    stages[dockerfile] = parsed.map((stage) => stage.name ?? `stage-${stage.index}`);
  }
  return stages;
}

/** Reads the allowlist; an entry needs a reason and an expiry date (issue #526 threat table). */
export function readAllowlist(file) {
  if (!existsSync(file)) {
    return [];
  }
  const parsed = readJson(file, "sbom-completeness");
  requireObject(parsed, "sbom-completeness: the allowlist");
  if (!Array.isArray(parsed.allow)) {
    throw new GateInputError("sbom-completeness: the allowlist must carry an `allow` array");
  }
  return parsed.allow;
}

/** The inventory the merged SBOM must contain, derived from the build inputs. */
export function expectedInventory({ root = ROOT, dockerfiles = DEFAULT_DOCKERFILES, allow = [] } = {}) {
  return {
    modules: reactorModules({ root }),
    layers: Object.keys(LAYER_ECOSYSTEM),
    imageStages: imageStages({ root, dockerfiles }),
    allow,
  };
}

/** A parsed SBOM with the fields the gate needs, or an undecidable input. */
export function parseBom(document, label = "sbom-completeness") {
  requireObject(document, `${label}: the SBOM`);
  if (!Array.isArray(document.components)) {
    throw new GateInputError(`${label}: the SBOM has no components array`);
  }
  if (document.components.length === 0) {
    throw new GateInputError(`${label}: the SBOM has an empty components array`);
  }
  return document.components.map((component) => ({
    name: component?.name ?? null,
    purl: typeof component?.purl === "string" ? component.purl : "",
  }));
}

/** The expected inventory, or an undecidable one when the derivation produced nothing. */
export function parseExpected(document, label = "sbom-completeness") {
  requireObject(document, `${label}: the expected inventory`);
  if (!Array.isArray(document.modules) || document.modules.length === 0) {
    throw new GateInputError(`${label}: the expected inventory has no modules`);
  }
  if (!Array.isArray(document.layers) || document.layers.length === 0) {
    throw new GateInputError(`${label}: the expected inventory has no layers`);
  }
  return document;
}

/**
 * Compares the inventory against the expectation; returns the findings.
 *
 * <p>A missing component is a finding (1), not an undecidable input: the gate could evaluate the
 * SBOM and the SBOM is incomplete.
 */
export function checkCompleteness(document, expected, now = new Date()) {
  const components = parseBom(document);
  const inventory = parseExpected(expected);
  const errors = [];
  const allow = Array.isArray(inventory.allow) ? inventory.allow : [];

  for (const entry of allow) {
    if (typeof entry?.reason !== "string" || entry.reason.trim() === "") {
      errors.push(`allowlist entry ${entry?.artifactId ?? "(unknown)"} has no reason`);
    }
    const expiry = new Date(entry?.expiresAt ?? "");
    if (Number.isNaN(expiry.getTime())) {
      errors.push(`allowlist entry ${entry?.artifactId ?? "(unknown)"} has no expiry date`);
    } else if (expiry.getTime() <= now.getTime()) {
      errors.push(
        `allowlist entry ${entry.artifactId} expired at ${entry.expiresAt}; remove the module or renew it`,
      );
    }
  }

  const waived = new Set(
    allow.filter((entry) => typeof entry?.artifactId === "string").map((entry) => entry.artifactId),
  );
  for (const module of inventory.modules) {
    const found = components.some((component) => component.purl.startsWith(module.purlPrefix));
    if (found || waived.has(module.artifactId)) {
      continue;
    }
    errors.push(`SBOM is missing component ${module.purlPrefix} (module ${module.module})`);
  }

  for (const layer of inventory.layers) {
    const ecosystem = LAYER_ECOSYSTEM[layer] ?? layer;
    const present = components.some((component) =>
      component.purl.startsWith(`pkg:${ecosystem}/`),
    );
    if (!present) {
      errors.push(`SBOM has no ${ecosystem} component for the ${layer} layer`);
    }
  }

  if (components.length < inventory.modules.length) {
    errors.push(
      `SBOM has ${components.length} components, fewer than the ${inventory.modules.length} reactor modules`,
    );
  }
  return errors;
}

/** Prints one annotation per finding so a reviewer sees exactly what vanished from the BOM. */
export function annotate(errors) {
  for (const error of errors) {
    console.error(`::error title=SBOM%20completeness::${error.replaceAll("\n", " ")}`);
  }
}

function parseArgs(argv) {
  const options = {
    root: ROOT,
    dockerfiles: DEFAULT_DOCKERFILES,
    allowlist: join(ROOT, DEFAULT_ALLOWLIST),
    emit: null,
    bom: null,
    expected: null,
    now: new Date(),
  };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    const value = argv[index + 1];
    if (arg === "--root") {
      options.root = resolve(value);
    } else if (arg === "--dockerfile") {
      options.dockerfiles = [...options.dockerfiles, value];
    } else if (arg === "--allowlist") {
      options.allowlist = resolve(value);
    } else if (arg === "--emit") {
      options.emit = value;
    } else if (arg === "--bom") {
      options.bom = value;
    } else if (arg === "--expected") {
      options.expected = value;
    } else if (arg === "--now") {
      options.now = new Date(value);
      if (Number.isNaN(options.now.getTime())) {
        throw new GateInputError(`sbom-completeness: --now must be an ISO date (received ${value})`);
      }
    } else {
      throw new GateInputError(`sbom-completeness: unknown argument ${arg}`);
    }
    index += 1;
  }
  return options;
}

function main() {
  try {
    const options = parseArgs(process.argv.slice(2));
    if (options.emit) {
      const inventory = expectedInventory({
        root: options.root,
        dockerfiles: options.dockerfiles,
        allow: readAllowlist(options.allowlist),
      });
      mkdirSync(dirname(options.emit), { recursive: true });
      writeFileSync(options.emit, `${JSON.stringify(inventory, null, 2)}\n`, "utf8");
      console.log(
        `SBOM expectation written to ${options.emit}: ${inventory.modules.length} module(s), ` +
          `${inventory.layers.length} layer(s), ${Object.keys(inventory.imageStages).length} Dockerfile(s)`,
      );
      return;
    }
    if (!options.bom || !options.expected) {
      throw new GateInputError(
        "sbom-completeness: --bom and --expected are required (or use --emit to generate the expectation)",
      );
    }
    const document = readJson(options.bom, "sbom-completeness");
    const expected = readJson(options.expected, "sbom-completeness");
    const errors = checkCompleteness(document, expected, options.now);
    if (errors.length > 0) {
      annotate(errors);
      console.error(`SBOM completeness check failed with ${errors.length} finding(s).`);
      process.exitCode = 1;
      return;
    }
    console.log(
      `SBOM completeness check passed: ${document.components.length} component(s), ` +
        `${expected.modules.length} reactor module(s), ${expected.layers.length} layer(s)`,
    );
  } catch (error) {
    process.exitCode = reportUndecidable("sbom-completeness", error);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main();
}
