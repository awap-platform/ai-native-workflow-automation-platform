import { createRequire } from "node:module";
import { pathToFileURL } from "node:url";

const require = createRequire(import.meta.url);
const typescript6 = require.resolve("typescript-6");

export async function resolve(specifier, context, nextResolve) {
  if (specifier === "typescript") {
    return { shortCircuit: true, url: pathToFileURL(typescript6).href, format: "commonjs" };
  }
  return nextResolve(specifier, context);
}
