// Loads the codegen toolchain against the `typescript-6` compatibility alias.
//
// TypeScript 7 (the `typescript` package used for typechecking) ships the native
// compiler without the JavaScript factory API that AST-based generators rely on.
// The repository already pins TypeScript 6 under the `typescript-6` alias for
// tooling that needs the JS API, so the OpenAPI generator resolves `typescript`
// to that alias instead of the native compiler.
import { register } from "node:module";

register("./typescript-6-hooks.mjs", import.meta.url);
