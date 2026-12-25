// Helpers for the scheduled DR integration suite (issue 646).
import { spawnSync } from "node:child_process";
import { randomUUID } from "node:crypto";

export const integrationEnabled = process.env.DR_INTEGRATION_TESTS === "1";

export function spawn(command, args, options = {}) {
  return spawnSync(command, args, {
    encoding: "utf8",
    timeout: options.timeout ?? 120000,
    env: options.env ?? process.env,
  });
}

export function docker(args, options = {}) {
  const result = spawn("docker", args, options);
  if (!options.allowFailure && result.status !== 0) {
    throw new Error(
      `docker ${args.join(" ")} failed (exit ${result.status}): ${result.stderr || result.stdout}`,
    );
  }
  return result;
}

export function uniqueName(prefix) {
  return `${prefix}-${randomUUID().slice(0, 8)}`;
}

export function cleanupContainers(names) {
  for (const name of names) {
    docker(["rm", "-f", name], { allowFailure: true, timeout: 60000 });
  }
}

export function cleanupNetwork(name) {
  if (name) {
    docker(["network", "rm", name], { allowFailure: true, timeout: 60000 });
  }
}

export function sleepSync(milliseconds) {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, milliseconds);
}

export function waitUntil(check, { attempts = 60, delayMs = 1000, label = "condition" } = {}) {
  for (let attempt = 1; attempt <= attempts; attempt += 1) {
    try {
      if (check()) {
        return true;
      }
    } catch {
      // retry until the timeout
    }
    sleepSync(delayMs);
  }
  throw new Error(`timed out waiting for ${label} after ${attempts} attempts`);
}

export function startPostgres(name) {
  docker([
    "run",
    "-d",
    "--name",
    name,
    "-e",
    "POSTGRES_USER=awap",
    "-e",
    "POSTGRES_PASSWORD=awap-test-password",
    "-e",
    "POSTGRES_DB=awap",
    "postgres:16-alpine",
  ]);
  waitUntil(
    () =>
      docker(["exec", name, "psql", "-U", "awap", "-d", "awap", "-Atc", "SELECT 1"], {
        allowFailure: true,
        timeout: 30000,
      }).status === 0,
    { attempts: 60, delayMs: 1000, label: `postgres ${name} readiness` },
  );
}
