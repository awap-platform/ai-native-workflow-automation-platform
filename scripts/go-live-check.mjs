#!/usr/bin/env node
/** Go-live prerequisite, DoD, link, rollback-gate and rehearsal validator. */
import { spawnSync } from "node:child_process";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import {
  ENVIRONMENTS,
  WORKLOAD_EXPECTATIONS,
  isImmutableImage,
  parseDocuments,
  validateOverlay,
} from "../infra/k8s/scripts/validate-overlays.mjs";
import { runCheck as runCanaryCheck } from "./check-canary-evidence.mjs";
import { checkLinks, extractLocalLinks } from "./check-doc-links.mjs";
import {
  EXIT,
  GateInputError,
  readInput,
  readJson,
  reportUndecidable,
  requireObject,
} from "./lib/gate-exit.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const VALID_ENVS = new Set(ENVIRONMENTS);
const VALID_MODES = new Set(["check", "prereq", "rehearsal"]);
const DIGEST_SUFFIX_RE = /@sha256:[a-f0-9]{64}$/;
export const GENERATOR_ID = "scripts/go-live-check.mjs";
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
  try {
    return (value.includes("://") ? new URL(value) : new URL(`https://${value}`)).hostname.toLowerCase();
  } catch {
    return value.trim().toLowerCase();
  }
}

function validUrlOrHost(value) {
  if (!value.includes("://")) return !/\s/.test(value);
  try {
    return ["http:", "https:"].includes(new URL(value).protocol);
  } catch {
    return false;
  }
}

export function isProductionTarget(env, endpoint = "") {
  const norm = String(env ?? "").trim().toLowerCase();
  if (norm === "prod" || norm === "production") return true;
  const host = extractHost(endpoint);
  return Boolean(host) && (host === "awap.example.com" || /(^|[.-])prod(uction)?([.-]|$)/i.test(host));
}

function checkKustomizationFallback(env, text, { root = ROOT, requireDigest = false } = {}) {
  const errors = [];
  const doc = parseDocuments(text)[0];
  const images = Array.isArray(doc?.images) ? doc.images : [];
  if (images.length === 0) {
    errors.push(`${env} overlay declares no images`);
  }
  const knownImages = new Set(Object.values(WORKLOAD_EXPECTATIONS).map((w) => w.image));
  for (const img of images) {
    const name = String(img?.name ?? "").trim();
    const effectiveName = String(img?.newName ?? name).trim();
    const tag = img?.newTag !== undefined ? String(img.newTag).trim() : "";
    const digest = img?.digest !== undefined ? String(img.digest).trim() : "";
    const expectedName = knownImages.has(name) ? name : effectiveName;
    const ref = digest ? `${effectiveName}@${digest}` : (tag ? `${effectiveName}:${tag}` : effectiveName);
    if (tag === "latest" || /:latest$/i.test(effectiveName) || /:latest$/i.test(tag)) {
      errors.push(`${name || effectiveName} uses mutable :latest tag; pin an environment tag or sha256 digest`);
    } else if (!isImmutableImage(ref, expectedName, env)) {
      errors.push(`${name || effectiveName} image ${ref} must use ${expectedName}:${env} or @sha256:<64 hex>`);
    } else if (requireDigest && !DIGEST_SUFFIX_RE.test(ref)) {
      errors.push(`${name || effectiveName} must pin digest sha256:<64 hex> in release mode`);
    }
  }

  const patches = Array.isArray(doc?.patches) ? doc.patches : [];
  for (const p of patches) {
    if (typeof p?.patch === "string" && p.patch.includes("managed.invalid")) {
      errors.push(`${env} overlay references managed.invalid placeholder`);
    }
  }
  const usesManaged = Array.isArray(doc?.resources) && doc.resources.some((r) => String(r).includes("platform/managed"));
  const depsPath = join(root, "infra/k8s/platform/managed/dependencies.yaml");
  if (env !== "dev" && usesManaged && existsSync(depsPath)) {
    const managedDocs = parseDocuments(readFileSync(depsPath, "utf8"));
    for (const svc of managedDocs.filter((d) => d.kind === "Service" && d.spec?.type === "ExternalName")) {
      if (svc.spec?.externalName === "managed.invalid") {
        const svcName = svc.metadata?.name;
        const patched = patches.some(
          (p) => p?.target?.kind === "Service" && p?.target?.name === svcName && typeof p.patch === "string" && p.patch.includes("/spec/externalName") && !p.patch.includes("managed.invalid"),
        );
        if (!patched) errors.push(`${env} overlay does not override managed.invalid for Service/${svcName}`);
      }
    }
  }
  return errors;
}

export function validateOverlayFile({
  env = "staging",
  root = ROOT,
  overlayText,
  renderedText,
  requireDigest = false,
  exec = spawnSync,
} = {}) {
  if (!VALID_ENVS.has(env)) {
    return [`unknown environment "${env}" (expected ${ENVIRONMENTS.join(", ")})`];
  }
  if (renderedText !== undefined) {
    return validateOverlay(env, renderedText, { requireDigest }).errors;
  }
  let text = overlayText;
  if (text === undefined) {
    const p = join(root, `infra/k8s/overlays/${env}/kustomization.yaml`);
    if (!existsSync(p)) return [`overlay missing for ${env}: infra/k8s/overlays/${env}/kustomization.yaml`];
    const rendered = exec("kubectl", ["kustomize", `infra/k8s/overlays/${env}`], { cwd: root, encoding: "utf8" });
    if (rendered.status === 0 && rendered.stdout) {
      return validateOverlay(env, rendered.stdout, { requireDigest }).errors;
    }
    if (rendered.error?.code !== "ENOENT") {
      return [`kustomize build ${env} failed: ${rendered.stderr || rendered.stdout || rendered.error?.message}`];
    }
    text = readFileSync(p, "utf8");
  }
  return checkKustomizationFallback(env, text, { root, requireDigest });
}

export function checkRehearsalProdGuard(env, envVars = {}) {
  for (const [label, target] of [
    ["env", ""],
    ["ARGOCD_SERVER", envVars.ARGOCD_SERVER],
    ["TARGET_ENDPOINT", envVars.TARGET_ENDPOINT],
    ["VAULT_ADDR", envVars.VAULT_ADDR],
  ]) {
    if (isProductionTarget(label === "env" ? env : "", target)) {
      return [`refusing to run rehearsal against production ${label}${target ? ` (${target})` : ""}`];
    }
  }
  return [];
}

function checkEnvVars(env, envVars = {}) {
  const argoErrors = [];
  const endpointErrors = [];
  const server = String(envVars.ARGOCD_SERVER ?? "").trim();
  const token = String(envVars.ARGOCD_AUTH_TOKEN ?? "").trim();
  if (!server || !token) {
    const missing = [!server && "ARGOCD_SERVER", !token && "ARGOCD_AUTH_TOKEN"].filter(Boolean).join(" and ");
    argoErrors.push(`missing ${missing}; cd.yml skips Argo CD sync without both secrets — configure them in the GitHub "${env}" environment (see docs/go-live-plan.md)`);
  } else if (!validUrlOrHost(server)) {
    argoErrors.push(`ARGOCD_SERVER is not a valid host or URL: ${server}`);
  }
  for (const key of ["TARGET_ENDPOINT", "VAULT_ADDR"]) {
    const val = String(envVars[key] ?? "").trim();
    if (!val) endpointErrors.push(`missing ${key}; set it for environment "${env}" before go-live`);
    else if (!validUrlOrHost(val)) endpointErrors.push(`${key} is not a valid URL: ${val}`);
  }
  return { argoErrors, endpointErrors };
}

export function validatePrereqs({ env = "staging", mode = "prereq", envVars = {}, root = ROOT, overlayText, renderedText, requireDigest = false } = {}) {
  if (!VALID_MODES.has(mode)) return [`unknown mode "${mode}" (expected check, prereq or rehearsal)`];
  if (mode === "rehearsal") {
    const guard = checkRehearsalProdGuard(env, envVars);
    if (guard.length > 0) return guard;
  }
  if (!VALID_ENVS.has(env)) return [`unknown environment "${env}" (expected ${ENVIRONMENTS.join(", ")})`];
  const { argoErrors, endpointErrors } = checkEnvVars(env, envVars);
  return [...argoErrors, ...endpointErrors, ...validateOverlayFile({ env, root, overlayText, renderedText, requireDigest })];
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
    if (m) {
      cur = { checked: m[1].toLowerCase() === "x", text: m[2].trim() };
      items.push(cur);
    } else if (cur && /^\s{2,}\S/.test(line)) {
      cur.text += ` ${line.trim()}`;
    } else {
      cur = null;
    }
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

export function validatePlanLinks(markdown, _planPath, root = ROOT) {
  const { errors } = checkLinks(root);
  const seen = new Set(extractLocalLinks(markdown).map((t) => t.split("#")[0]));
  for (const req of REQUIRED_PLAN_LINKS) {
    if (!seen.has(req)) errors.push(`go-live plan missing required link: ${req}`);
  }
  return errors;
}

export function validateRollbackGateFromRoot(root = ROOT) {
  const evPath = join(root, "docs/release/evidence/canary-drill.json");
  const polPath = join(root, "infra/release/canary-policy.json");
  try {
    return runCanaryCheck(evPath, polPath).errors.map((e) => `rollback gate: ${e}`);
  } catch (e) {
    return [`rollback gate: ${e.message}`];
  }
}

export function validateRehearsalEvidence(ev, { release = false } = {}) {
  if (!ev || typeof ev !== "object" || Array.isArray(ev)) return ["rehearsal evidence must be a JSON object"];
  const errors = [];
  if (ev.issue !== undefined && (!Number.isInteger(ev.issue) || ev.issue <= 0)) {
    errors.push("rehearsal issue must be a positive integer when provided");
  }
  if (typeof ev.executedAt !== "string" || Number.isNaN(Date.parse(ev.executedAt))) {
    errors.push("rehearsal executedAt must be a valid ISO timestamp");
  }
  if (ev.environment !== "staging") errors.push(`rehearsal environment must be staging (got ${ev.environment})`);
  if (typeof ev.liveCluster !== "boolean") errors.push("rehearsal liveCluster must be a boolean");

  const s = ev.signOff;
  const signStatus = s?.status;
  if (!s || !["PENDING", "PASS", "BLOCKED_ON_SECRETS"].includes(signStatus)) {
    errors.push("rehearsal signOff requires status (PENDING, PASS or BLOCKED_ON_SECRETS)");
  } else if (signStatus === "PENDING") {
    if (s.owner !== null && s.owner !== undefined && String(s.owner).trim() !== "") {
      errors.push("pending rehearsal signOff must not assign an owner");
    }
    if (s.timestamp !== null && s.timestamp !== undefined && String(s.timestamp).trim() !== "") {
      errors.push("pending rehearsal signOff must not set a timestamp");
    }
  } else {
    if (ev.generatedBy !== GENERATOR_ID) {
      errors.push(`rehearsal evidence with ${signStatus} signOff must be generated by ${GENERATOR_ID}`);
    }
    if (!String(s.owner ?? "").trim() || Number.isNaN(Date.parse(s.timestamp ?? ""))) {
      errors.push(`rehearsal ${signStatus} signOff requires owner and valid timestamp`);
    }
  }

  if (ev.liveCluster === false) {
    const ra = ev.riskAcceptance;
    if (!ra || ra.required !== true || !String(ra.reason ?? "").trim() || !["PENDING", "ACCEPTED"].includes(ra.status)) {
      errors.push("non-live rehearsal must include riskAcceptance { required: true, status (PENDING or ACCEPTED), reason }");
    } else if (ra.status === "PENDING" && ra.owner !== null && ra.owner !== undefined && String(ra.owner).trim() !== "") {
      errors.push("pending riskAcceptance must not assign an owner");
    } else if (ra.status === "ACCEPTED" && !String(ra.owner ?? "").trim()) {
      errors.push("accepted riskAcceptance requires an owner");
    }
  }

  if (!Array.isArray(ev.checks) || ev.checks.length === 0) {
    errors.push("rehearsal checks must be a non-empty array");
  } else {
    for (const c of ev.checks) {
      if (!c?.id || !["PASS", "BLOCKED", "FAIL"].includes(c.status)) {
        errors.push(`rehearsal check has invalid id or status: ${JSON.stringify(c)}`);
      } else if (c.status === "FAIL") {
        errors.push(`rehearsal check failed: ${c.id}`);
      }
    }
  }
  for (const flag of ["linksVerified", "overlayChecked", "dodValidated"]) {
    if (ev[flag] !== true) errors.push(`rehearsal ${flag} must be true`);
  }
  if (ev.rollbackEvidenceGate !== "PASS") errors.push("rehearsal rollbackEvidenceGate must be PASS");

  if (release) {
    if (ev.liveCluster !== true) errors.push("rehearsal evidence must record liveCluster: true before release");
    if (signStatus !== "PASS") errors.push("rehearsal signOff.status must be PASS before release");
    if (Array.isArray(ev.checks) && ev.checks.some((c) => c.status !== "PASS")) {
      errors.push("all rehearsal checks must be PASS before release");
    }
    if (ev.riskAcceptance?.required && ev.riskAcceptance?.status !== "ACCEPTED") {
      errors.push("rehearsal riskAcceptance must be ACCEPTED before release");
    }
  }
  return errors;
}

export function buildRehearsalRecord({ env = "staging", envVars = {}, root = ROOT, planErrors, overlayErrors, dodErrors, rollbackErrors, issue }) {
  const { argoErrors, endpointErrors } = checkEnvVars(env, envVars);
  const liveCluster = argoErrors.length === 0 && endpointErrors.length === 0 && overlayErrors.length === 0 && planErrors.length === 0 && dodErrors.length === 0 && rollbackErrors.length === 0;
  const argoMissing = !String(envVars.ARGOCD_SERVER ?? "").trim() || !String(envVars.ARGOCD_AUTH_TOKEN ?? "").trim();
  const endpointMissing = !String(envVars.TARGET_ENDPOINT ?? "").trim() || !String(envVars.VAULT_ADDR ?? "").trim();

  const record = {
    ...(issue !== undefined ? { issue } : {}),
    generatedBy: GENERATOR_ID,
    executedAt: new Date().toISOString(),
    environment: env,
    liveCluster,
    signOff: {
      status: "PENDING",
      owner: null,
      timestamp: null,
      requiredRole: "platform-sre",
    },
    checks: [
      { id: "plan_links", status: planErrors.length === 0 ? "PASS" : "FAIL", detail: planErrors.length === 0 ? "go-live plan and local doc links resolve" : planErrors.join("; ") },
      { id: "rollback_evidence_gate", status: rollbackErrors.length === 0 ? "PASS" : "FAIL", detail: rollbackErrors.length === 0 ? "canary-drill.json passes check-canary-evidence.mjs" : rollbackErrors.join("; ") },
      { id: "overlay_immutable", status: overlayErrors.length === 0 ? "PASS" : "FAIL", detail: overlayErrors.length === 0 ? `${env} overlay uses immutable tags and overrides managed.invalid` : overlayErrors.join("; ") },
      { id: "dod_owned_and_dated", status: dodErrors.length === 0 ? "PASS" : "FAIL", detail: dodErrors.length === 0 ? "open DoD items carry owner and ISO due date" : dodErrors.join("; ") },
      { id: "prod_rehearsal_guard", status: "PASS", detail: "rehearsal mode rejects prod env and production endpoints" },
      { id: "argocd_credentials", status: argoErrors.length === 0 ? "PASS" : (argoMissing ? "BLOCKED" : "FAIL"), detail: argoErrors.length === 0 ? "ARGOCD_SERVER and ARGOCD_AUTH_TOKEN configured" : argoErrors.join("; ") },
      { id: "staging_endpoints_and_vault", status: endpointErrors.length === 0 ? "PASS" : (endpointMissing ? "BLOCKED" : "FAIL"), detail: endpointErrors.length === 0 ? "TARGET_ENDPOINT and VAULT_ADDR configured" : endpointErrors.join("; ") },
    ],
    linksVerified: planErrors.length === 0,
    overlayChecked: overlayErrors.length === 0,
    dodValidated: dodErrors.length === 0,
    rollbackEvidenceGate: rollbackErrors.length === 0 ? "PASS" : "FAIL",
    riskAcceptance: liveCluster
      ? { required: false, status: "NOT_REQUIRED", owner: null, reason: "Live staging prerequisites verified." }
      : {
          required: true,
          status: "PENDING",
          owner: null,
          requiredRole: "platform-sre",
          reason: "Staging Argo CD credentials, Vault address and cluster endpoint are absent locally/in CI; live cluster sync and DoD sign-off remain pending.",
        },
  };
  return { record, prereqErrors: [...argoErrors, ...endpointErrors] };
}

function arg(argv, flag, fallback) {
  const idx = argv.indexOf(flag);
  if (idx < 0) return fallback;
  const val = argv[idx + 1];
  if (val === undefined || val.startsWith("--")) {
    throw new GateInputError(`go-live-check: ${flag} requires a value`);
  }
  return val;
}

export function main(argv = process.argv.slice(2), envVars = process.env, log = console.log, logErr = console.error) {
  let root, env, mode, release, requireDigest, requireEnv, planPath, dodPath, rehPath, outPath, issue;
  try {
    root = resolve(arg(argv, "--root", ROOT));
    env = arg(argv, "--env", "staging");
    mode = arg(argv, "--mode", "check");
    release = argv.includes("--release");
    requireDigest = release || argv.includes("--require-digest");
    requireEnv = argv.includes("--require-env");
    planPath = resolve(root, arg(argv, "--plan", "docs/go-live-plan.md"));
    dodPath = resolve(root, arg(argv, "--dod", "docs/e2e-deploy-dod.md"));
    rehPath = resolve(root, arg(argv, "--rehearsal", "docs/release/evidence/go-live-rehearsal.json"));
    outPath = arg(argv, "--out", undefined);
    const rawIssue = arg(argv, "--issue", undefined);
    if (rawIssue !== undefined) {
      issue = Number(rawIssue);
      if (!Number.isInteger(issue) || issue <= 0) throw new GateInputError(`go-live-check: invalid --issue "${rawIssue}"`);
    }
  } catch (error) {
    return reportUndecidable("go-live-check", error);
  }

  if (!VALID_MODES.has(mode)) {
    logErr(`go-live-check failed (${env}, mode=${mode}):\n  - unknown mode "${mode}" (expected check, prereq or rehearsal)`);
    return EXIT.FAIL;
  }
  if (mode === "rehearsal") {
    const guard = checkRehearsalProdGuard(env, envVars);
    if (guard.length > 0) {
      logErr(`go-live-check failed (${env}, mode=${mode}):\n  - ${guard[0]}`);
      return EXIT.FAIL;
    }
  }
  if (!VALID_ENVS.has(env)) {
    logErr(`go-live-check failed (${env}, mode=${mode}):\n  - unknown environment "${env}" (expected ${ENVIRONMENTS.join(", ")})`);
    return EXIT.FAIL;
  }

  const overlayErrors = validateOverlayFile({ env, root, requireDigest });
  let planText, dodText;
  try {
    planText = readInput(planPath, "go-live-plan");
    dodText = readInput(dodPath, "e2e-deploy-dod");
  } catch (error) {
    return reportUndecidable("go-live-check", error);
  }
  const planErrors = validatePlanLinks(planText, planPath, root);
  const dodErrors = validateDod(dodText, { release });
  const rollbackErrors = validateRollbackGateFromRoot(root);

  const errors = [...overlayErrors, ...planErrors, ...dodErrors, ...rollbackErrors];
  if (mode === "rehearsal" && outPath) {
    const { record, prereqErrors } = buildRehearsalRecord({ env, envVars, root, planErrors, overlayErrors, dodErrors, rollbackErrors, issue });
    const fullOut = resolve(root, outPath);
    mkdirSync(dirname(fullOut), { recursive: true });
    writeFileSync(fullOut, `${JSON.stringify(record, null, 2)}\n`, "utf8");
    errors.push(...prereqErrors, ...validateRehearsalEvidence(record, { release }));
  } else {
    try {
      const rehObj = requireObject(readJson(rehPath, "go-live-rehearsal"), "go-live-rehearsal");
      errors.push(...validateRehearsalEvidence(rehObj, { release }));
    } catch (error) {
      return reportUndecidable("go-live-check", error);
    }
    if (release || requireEnv || mode === "prereq" || mode === "rehearsal") {
      const { argoErrors, endpointErrors } = checkEnvVars(env, envVars);
      errors.push(...argoErrors, ...endpointErrors);
    }
  }

  if (errors.length > 0) {
    logErr(`go-live-check failed (${env}, mode=${mode}):`);
    for (const e of errors) logErr(`  - ${e}`);
    return EXIT.FAIL;
  }
  log(`go-live-check: OK (${env}, mode=${mode}, release=${release})`);
  return EXIT.PASS;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) process.exitCode = main();
