#!/usr/bin/env node
// SLO catalogue gate (issue #659): validates infra/observability/slo.json against the metric
// catalog, the Prometheus rule file and the operations runbook anchors.
import process from "node:process";
import { pathToFileURL } from "node:url";

import { validateCommittedSloCatalogue } from "./lib/slo-catalogue.mjs";

export function main() {
  try {
    const { catalogue, violations } = validateCommittedSloCatalogue();
    if (violations.length > 0) {
      console.error(`slo-catalogue: ${violations.length} violation(s)`);
      for (const violation of violations) {
        console.error(`  - ${violation}`);
      }
      return 1;
    }
    console.log(
      `slo-catalogue: ${catalogue.services.length} SLO(s) and ${Object.keys(catalogue.alert_map).length} alert map entries validated`,
    );
    return 0;
  } catch (error) {
    console.error(`slo-catalogue: ${error.message} [exit 2: cannot evaluate input]`);
    return 2;
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
