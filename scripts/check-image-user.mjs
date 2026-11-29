#!/usr/bin/env node
/**
 * Asserts that built container images run as the non-root UID pinned by the Kubernetes
 * securityContext (issue #407).
 *
 * Usage:
 *   node scripts/check-image-user.mjs --image awap-backend=ghcr.io/org/awap-backend:ci \
 *     --image awap-frontend=ghcr.io/org/awap-frontend:ci
 */

import { spawnSync } from "node:child_process";
import { pathToFileURL } from "node:url";

export const REQUIRED_UID = "10001";

/** Splits `Config.User` into its numeric/name user and group parts. */
export function parseUser(raw) {
  const value = String(raw ?? "").trim();
  if (value === "") {
    return { user: null, group: null };
  }
  const [user, group] = value.split(":");
  return { user: user || null, group: group || null };
}

/** True only when the configured user is the required numeric UID. */
export function isRequiredUid(raw, expected = REQUIRED_UID) {
  return parseUser(raw).user === expected;
}

/** Reads Config.User for one image with `docker image inspect`. */
export function inspectImageUser(image, exec) {
  return exec("docker", ["image", "inspect", "--format", "{{.Config.User}}", image]);
}

/** Checks every image, returning a result per image (no process exit). */
export function checkImages(images, exec, expected = REQUIRED_UID) {
  return images.map(({ name, image }) => {
    const result = inspectImageUser(image, exec);
    if (result.status !== 0) {
      return {
        name,
        image,
        ok: false,
        configured: null,
        reason: `docker image inspect failed for ${image}: ${result.stderr || result.stdout}`,
      };
    }
    const configured = String(result.stdout ?? "").trim();
    const ok = isRequiredUid(configured, expected);
    return {
      name,
      image,
      ok,
      configured,
      reason: ok
        ? `${name} runs as UID ${expected}`
        : `${name} runs as "${configured || "root"}", expected UID ${expected}`,
    };
  });
}

export function parseArgs(argv) {
  const options = { images: [], expected: REQUIRED_UID };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === "--image") {
      const spec = argv[++index];
      const separator = String(spec ?? "").indexOf("=");
      if (separator <= 0 || separator === spec.length - 1) {
        throw new Error(`--image expects <name>=<ref>, got "${spec ?? ""}"`);
      }
      options.images.push({ name: spec.slice(0, separator), image: spec.slice(separator + 1) });
    } else if (arg === "--expected") {
      options.expected = argv[++index];
      if (!options.expected) {
        throw new Error("--expected requires a UID");
      }
    } else {
      throw new Error(`Unknown argument: ${arg}`);
    }
  }
  if (options.images.length === 0) {
    throw new Error("At least one --image is required");
  }
  return options;
}

function run(command, args) {
  return spawnSync(command, args, { encoding: "utf8" });
}

export function main(argv = process.argv.slice(2), exec = run, log = console.log) {
  let options;
  try {
    options = parseArgs(argv);
  } catch (error) {
    log(`FAIL: ${error.message}`);
    return 1;
  }

  let failed = false;
  for (const result of checkImages(options.images, exec, options.expected)) {
    if (result.ok) {
      log(`OK: ${result.reason}`);
    } else {
      log(`FAIL: ${result.reason}`);
      failed = true;
    }
  }
  return failed ? 1 : 0;
}

const invokedDirectly =
  process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;
if (invokedDirectly) {
  process.exitCode = main();
}
