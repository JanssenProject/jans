import {
  CustomPolicies as GeneratedCustomPolicies,
  initSync as initializeGeneratedModule,
} from "cedarling:generated-glue";
import type { InitInput, InitOutput } from "@generated/cedarling_wasm.js";
import loadWasmBytes from "cedarling:wasm-file";

import { createRuntime } from "./runtime.js";

async function initializeInput(
  input: InitInput | Promise<InitInput>,
): Promise<InitOutput> {
  const value = await input;
  if (
    value instanceof WebAssembly.Module ||
    value instanceof ArrayBuffer ||
    ArrayBuffer.isView(value)
  ) {
    return initializeGeneratedModule(value);
  }
  const response = value instanceof Response ? value : await fetch(value);
  if (!response.ok) {
    throw new Error(
      `Cedarling WASM asset could not be loaded: ${response.status}`,
    );
  }
  return initializeGeneratedModule(await response.arrayBuffer());
}

const cedarling = createRuntime(async () => {
  const bytes = await loadWasmBytes();
  const copy = new Uint8Array(bytes.byteLength);
  copy.set(bytes);
  return WebAssembly.compile(copy);
}, initializeInput);

export const init: typeof import("@generated/cedarling_wasm.js").init =
  cedarling.init;
export const initSync: typeof import("@generated/cedarling_wasm.js").initSync =
  cedarling.initSync;
export const initWasm: typeof import("@generated/cedarling_wasm.js").default =
  cedarling.initWasm;
export const initFromArchiveBytes: typeof import("@generated/cedarling_wasm.js").initFromArchiveBytes =
  cedarling.initFromArchiveBytes;
// A type alias too: the constant hides the type from `export type *`.
export const CustomPolicies: typeof import("@generated/cedarling_wasm.js").CustomPolicies =
  GeneratedCustomPolicies;
export type CustomPolicies =
  import("@generated/cedarling_wasm.js").CustomPolicies;
export { initWasm as default };
export type * from "@generated/cedarling_wasm.js";
