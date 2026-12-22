#!/usr/bin/env node
/** Go-live prerequisite, DoD, link, rollback-gate and rehearsal validator (issue #664). */
import { existsSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { assertCanarySchema, validateCanaryEvidence } from "./check-canary-evidence.mjs";
import { extractLocalLinks, validateLink } from "./check-doc-links.mjs";
import { EXIT, readInput, readJson, reportUndecidable, requireObject } from "./lib/gate-exit.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const VALID_ENVS = new Set(["dev", "staging", "prod"]);
const DIGEST_RE = /^sha256:[a-f0-9]{64}$/;
export const REQUIRED_PLAN_LINKS = Object.freeze([
  "release-runbook.md",
  "dr-runbook.md",
  "secret-rotation.md",
  "incident-response-runbook.md",
  "e2e-deploy-dod.md",
  "release/evidence/canary-drill.json",
  "release/evidence/go-live-rehearsal.json",
]);

function extractHost(value) {
  if (typeof value !== "string" || !value.trim()) return "";
  try { return (value.includes("://") ? new URL(value) : new URL(`https://${value}`)).hostname.toLowerCase(); }
  catch { return value.trim().toLowerCase(); }
}

function validUrlOrHost(value) {
  if (!value.includes("://")) return !/\s/.test(value);
  try { return ["http:", "https:"].includes(new URL(value).protocol); } catch { return false; }
}

export function isProductionTarget(env, endpoint = "") {
  const norm = String(env ?? "").trim().toLowerCase();
  if (norm === "prod" || norm === "production") return true;
  const host = extractHost(endpoint);
  return Boolean(host) && (host === "awap.example.com" || /(^|[.-])prod(uction)?([.-]|$)/i.test(host));
}

export function parseOverlayImages(text) {
  const images = [];
  let inImages = false;
  let current = null;
  for (const line of String(text ?? "").split(/\r?\n/)) {
    if (/^images:\s*$/.test(line)) { inImages = true; continue; }
    if (inImages && /^\S/.test(line)) break;
    if (!inImages) continue;
    const item = /^\s*-\s+name:\s*(\S+)/.exec(line);
    if (item) { current = { name: item[1] }; images.push(current); continue; }
    const field = current && /^\s+(newTag|digest):\s*(\S+)/.exec(line);
    if (field) current[field[1]] = field[2].replace(/^['"]|['"]$/g, "");
  }
  return images;
}

export function validateOverlayFile({ env = "staging", root = ROOT, overlayText, overlayImages, requireDigest = false } = {}) {
  const errors = [];
  let text = overlayText;
  if (text === undefined && !overlayImages) {
    const p = join(root, `infra/k8s/overlays/${env}/kustomization.yaml`);
    if (!existsSync(p)) return [`overlay missing for ${env}: infra/k8s/overlays/${env}/kustomization.yaml`];
    text = readFileSync(p, "utf8");
  }
  if (text?.includes("managed.invalid")) errors.push(`${env} overlay still contains managed.invalid placeholder`);
  const images = overlayImages ?? (text !== undefined ? parseOverlayImages(text) : []);
  if ((text !== undefined || overlayImages) && images.length === 0) errors.push(`${env} overlay declares no images`);
  for (const img of images) {
    const tag = String(img.newTag ?? "");
    const digest = String(img.digest ?? "");
    if (tag === "latest" || /:latest$/i.test(`${img.name ?? ""}`) || /:latest$/i.test(tag)) {
      errors.push(`${img.name} uses mutable :latest tag; pin an environment tag or sha256 digest`);
    } else if (!tag && !digest) errors.push(`${img.name} is missing newTag or digest`);
    else if (requireDigest && !DIGEST_RE.test(digest)) errors.push(`${img.name} must pin digest sha256:<64 hex> in release mode`);
  }
  return errors;
}

export function validatePrereqs({ env = "staging", mode = "prereq", envVars = {}, root = ROOT, overlayText, overlayImages, requireDigest = false } = {}) {
  if (mode === "rehearsal") {
    for (const [label, target] of [["env", ""], ["ARGOCD_SERVER", envVars.ARGOCD_SERVER], ["TARGET_ENDPOINT", envVars.TARGET_ENDPOINT]]) {
      if (isProductionTarget(label === "env" ? env : "", target)) {
        return [`refusing to run rehearsal against production ${label}${target ? ` (${target})` : ""}`];
      }
    }
  }
  if (!VALID_ENVS.has(env)) return [`unknown environment "${env}" (expected dev, staging or prod)`];
  const errors = [];
  const server = String(envVars.ARGOCD_SERVER ?? "").trim();
  const token = String(envVars.ARGOCD_AUTH_TOKEN ?? "").trim();
  if (!server || !token) {
    const missing = [!server && "ARGOCD_SERVER", !token && "ARGOCD_AUTH_TOKEN"].filter(Boolean).join(" and ");
    errors.push(`missing ${missing}; cd.yml skips Argo CD sync without both secrets — configure them in the GitHub "${env}" environment (see docs/go-live-plan.md)`);
  } else if (!validUrlOrHost(server)) errors.push(`ARGOCD_SERVER is not a valid host or URL: ${server}`);
  for (const key of ["TARGET_ENDPOINT", "VAULT_ADDR"]) {
    const val = String(envVars[key] ?? "").trim();
    if (!val) errors.push(`missing ${key}; set it for environment "${env}" before go-live`);
    else if (!validUrlOrHost(val)) errors.push(`${key} is not a valid URL: ${val}`);
  }
  return [...errors, ...validateOverlayFile({ env, root, overlayText, overlayImages, requireDigest })];
}

function isValidIsoDate(value) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  const parsed = new Date(`${value}T00:00:00.000Z`);
  return !Number.isNaN(parsed.getTime()) && parsed.toISOString().slice(0, 10) === value;
}

export function validateDod(markdown, { release = false } = {}) {
  const items = [];
  let cur = null;
  for (const line of String(markdown ?? "").split(/\r?\n/)) {
    const m = /^\s*-\s+\[([ xX])\]\s+(.*)$/.exec(line);
    if (m) { cur = { checked: m[1].toLowerCase() === "x", text: m[2].trim() }; items.push(cur); }
    else if (cur && /^\s{2,}\S/.test(line)) cur.text += ` ${line.trim()}`;
    else cur = null;
  }
  if (items.length === 0) return ["docs/e2e-deploy-dod.md has no checklist items"];
  const errors = [];
  for (const item of items) {
    const label = item.text.slice(0, 64);
    if (item.checked) {
      if (!/\bevidence:\s*\S+/i.test(item.text) && !/\[[^\]]+\]\([^)]+\)/.test(item.text)) {
        errors.push(`checked DoD item lacks evidence: ${label}`);
      }
    } else if (release) {
      errors.push(`unchecked DoD item at release time: ${label}`);
    } else {
      if (!/\bowner:\s*[A-Za-z0-9_.-]+/i.test(item.text)) errors.push(`unchecked DoD item missing owner: ${label}`);
      const due = /\bdue:\s*(\d{4}-\d{2}-\d{2})\b/i.exec(item.text);
      if (!due || !isValidIsoDate(due[1])) errors.push(`unchecked DoD item missing valid due date (YYYY-MM-DD): ${label}`);
    }
  }
  return errors;
}

export function validatePlanLinks(markdown, planPath, root = ROOT) {
  const links = extractLocalLinks(markdown);
  const errors = links.map((t) => validateLink(planPath, t, root)).filter(Boolean);
  const seen = new Set(links.map((t) => t.split("#")[0]));
  for (const req of REQUIRED_PLAN_LINKS) {
    if (!seen.has(req)) errors.push(`go-live plan missing required link: ${req}`);
  }
  return errors;
}

export function validateRollbackGateFromRoot(root = ROOT) {
  const evPath = join(root, "docs/release/evidence/canary-drill.json");
  const polPath = join(root, "infra/release/canary-policy.json");
  if (!existsSync(evPath)) return ["rollback evidence missing: docs/release/evidence/canary-drill.json"];
  if (!existsSync(polPath)) return ["canary policy missing: infra/release/canary-policy.json"];
  try {
    const ev = readJson(evPath, "go-live-check");
    const pol = readJson(polPath, "go-live-check");
    assertCanarySchema(ev, pol);
    return validateCanaryEvidence(ev, pol).map((e) => `rollback gate: ${e}`);
  } catch (e) { return [`rollback gate invalid: ${e.message}`]; }
}

export function validateRehearsalEvidence(ev) {
  if (!ev || typeof ev !== "object" || Array.isArray(ev)) return ["rehearsal evidence must be a JSON object"];
  const errors = [];
  if (ev.issue !== 664) errors.push("rehearsal issue must be 664");
  if (typeof ev.executedAt !== "string" || Number.isNaN(Date.parse(ev.executedAt))) errors.push("rehearsal executedAt must be a valid ISO timestamp");
  if (ev.environment !== "staging") errors.push(`rehearsal environment must be staging (got ${ev.environment})`);
  if (typeof ev.liveCluster !== "boolean") errors.push("rehearsal liveCluster must be a boolean");
  if (ev.liveCluster === false && (!ev.riskAcceptance?.required || !String(ev.riskAcceptance.owner ?? "").trim() || !String(ev.riskAcceptance.reason ?? "").trim())) {
    errors.push("non-live rehearsal must include riskAcceptance { required: true, owner, reason }");
  }
  const s = ev.signOff;
  if (!s || !String(s.owner ?? "").trim() || Number.isNaN(Date.parse(s.timestamp ?? "")) || !["PASS", "BLOCKED_ON_SECRETS"].includes(s.status)) {
    errors.push("rehearsal signOff requires owner, valid timestamp and status (PASS or BLOCKED_ON_SECRETS)");
  }
  if (!Array.isArray(ev.checks) || ev.checks.length === 0) errors.push("rehearsal checks must be a non-empty array");
  else for (const c of ev.checks) {
    if (!c?.id || !["PASS", "BLOCKED", "FAIL"].includes(c.status)) errors.push(`rehearsal check has invalid id or status: ${JSON.stringify(c)}`);
    else if (c.status === "FAIL") errors.push(`rehearsal check failed: ${c.id}`);
  }
  for (const flag of ["linksVerified", "overlayChecked", "dodValidated"]) {
    if (ev[flag] !== true) errors.push(`rehearsal ${flag} must be true`);
  }
  if (ev.rollbackEvidenceGate !== "PASS") errors.push("rehearsal rollbackEvidenceGate must be PASS");
  return errors;
}

const arg = (argv, flag, fallback) => (argv.indexOf(flag) >= 0 ? argv[argv.indexOf(flag) + 1] : fallback);

export function main(argv = process.argv.slice(2), envVars = process.env, log = console.log, logErr = console.error) {
  const root = resolve(arg(argv, "--root", ROOT));
  const env = arg(argv, "--env", "staging");
  const mode = arg(argv, "--mode", "check");
  const release = argv.includes("--release");
  const requireDigest = release || argv.includes("--require-digest");
  const planPath = resolve(root, arg(argv, "--plan", "docs/go-live-plan.md"));
  const dodPath = resolve(root, arg(argv, "--dod", "docs/e2e-deploy-dod.md"));
  const rehPath = resolve(root, arg(argv, "--rehearsal", "docs/release/evidence/go-live-rehearsal.json"));
  const errors = (release || argv.includes("--require-env") || mode === "prereq" || mode === "rehearsal")
    ? validatePrereqs({ env, mode, envVars, root, requireDigest })
    : (VALID_ENVS.has(env) ? validateOverlayFile({ env, root, requireDigest }) : [`unknown environment "${env}"`]);
  try {
    errors.push(...validatePlanLinks(readInput(planPath, "go-live-plan"), planPath, root));
    errors.push(...validateDod(readInput(dodPath, "e2e-deploy-dod"), { release }));
    errors.push(...validateRehearsalEvidence(requireObject(readJson(rehPath, "go-live-rehearsal"), "go-live-rehearsal")));
  } catch (error) { return reportUndecidable("go-live-check", error); }
  errors.push(...validateRollbackGateFromRoot(root));
  if (errors.length > 0) {
    logErr(`go-live-check failed (${env}, mode=${mode}):`);
    for (const e of errors) logErr(`  - ${e}`);
    return EXIT.FAIL;
  }
  log(`go-live-check: OK (${env}, mode=${mode}, release=${release})`);
  return EXIT.PASS;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) process.exitCode = main();
