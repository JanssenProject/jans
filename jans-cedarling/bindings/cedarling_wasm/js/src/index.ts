import initializeGeneratedWasm, {
  CustomPolicies as GeneratedCustomPolicies,
} from "cedarling:generated-glue";
import wasmBytes from "cedarling:wasm-bytes";

import { createRuntime } from "./runtime.js";

const cedarling = createRuntime(async () => {
  if (typeof wasmBytes === "string") {
    const response = await fetch(wasmBytes);
    if (!response.ok)
      throw new Error("Cedarling WASM asset could not be loaded");
    return WebAssembly.compile(await response.arrayBuffer());
  }
  const copy = new Uint8Array(wasmBytes.byteLength);
  copy.set(wasmBytes);
  return WebAssembly.compile(copy);
}, initializeGeneratedWasm);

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
