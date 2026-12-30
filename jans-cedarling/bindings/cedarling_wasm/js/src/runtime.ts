import {
  CustomPolicies,
  init as generatedInit,
  initFromArchiveBytes as generatedInitFromArchiveBytes,
  initSync as generatedInitSync,
} from "cedarling:generated-glue";
import type {
  InitInput,
  InitOutput,
  SyncInitInput,
} from "@generated/cedarling_wasm.js";

type GeneratedInitWasm = typeof import("@generated/cedarling_wasm.js").default;
type InitWasmInput = Parameters<GeneratedInitWasm>[0];
type InitializeInput = (
  input: InitInput | Promise<InitInput>,
) => Promise<InitOutput>;

// `compile` is synchronous, so it cannot load the WASM module as `init` does.
function requireLoadedModule(isLoaded: () => boolean): typeof CustomPolicies {
  const compile = CustomPolicies.compile;
  CustomPolicies.compile = (setId, policyText) => {
    if (!isLoaded()) {
      const error = new Error(
        "Cedarling is not initialized: await init() or initWasm() before CustomPolicies.compile()",
      );
      error.name = "CompileCustomPoliciesError";
      throw Object.assign(error, { code: "NotInitialized" });
    }
    return compile(setId, policyText);
  };
  return CustomPolicies;
}

export function createRuntime(
  loadModule: () => Promise<WebAssembly.Module>,
  initializeInput?: InitializeInput,
) {
  let initialized: Promise<InitOutput> | undefined;
  let loaded = false;

  function initialize(
    operation: () => Promise<InitOutput>,
  ): Promise<InitOutput> {
    if (initialized === undefined) {
      const attempt = operation().then(
        (output) => {
          loaded = true;
          return output;
        },
        (error: unknown) => {
          if (initialized === attempt) initialized = undefined;
          throw error;
        },
      );
      initialized = attempt;
    }
    return initialized;
  }

  function initWasm(input?: InitWasmInput): Promise<InitOutput> {
    const moduleOrPath =
      input !== undefined &&
      typeof input === "object" &&
      input !== null &&
      "module_or_path" in input
        ? input.module_or_path
        : input;
    return initialize(() => {
      if (moduleOrPath === undefined) {
        return loadModule().then((module) => generatedInitSync({ module }));
      }
      if (initializeInput === undefined) {
        throw new TypeError("Cedarling edge initialization accepts no input");
      }
      return initializeInput(moduleOrPath);
    });
  }

  function initSync(
    input: { module: SyncInitInput } | SyncInitInput,
  ): InitOutput {
    const output = generatedInitSync(input);
    initialized = Promise.resolve(output);
    loaded = true;
    return output;
  }

  return Object.freeze({
    CustomPolicies: requireLoadedModule(() => loaded),
    initWasm,
    initSync,
    async init(
      config: Parameters<typeof generatedInit>[0],
    ): Promise<Awaited<ReturnType<typeof generatedInit>>> {
      await initWasm();
      return generatedInit(config);
    },
    async initFromArchiveBytes(
      config: Parameters<typeof generatedInitFromArchiveBytes>[0],
      archiveBytes: Parameters<typeof generatedInitFromArchiveBytes>[1],
    ): Promise<Awaited<ReturnType<typeof generatedInitFromArchiveBytes>>> {
      await initWasm();
      return generatedInitFromArchiveBytes(config, archiveBytes);
    },
  });
}
