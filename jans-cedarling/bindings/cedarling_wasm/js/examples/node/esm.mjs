import { readFile } from "node:fs/promises";

import { initFromArchiveBytes } from "@janssenproject/cedarling_wasm";
import { createConsoleReporter } from "../shared/presentation.mjs";
import { runCedarling } from "../shared/run-cedarling.mjs";
import { runTraceDemo } from "../shared/run-trace.mjs";

try {
  const archive = await readFile(
    new URL("../.build/policy-store.cjar", import.meta.url),
  );
  const trace = process.argv.includes("--trace");
  const run = trace ? runTraceDemo : runCedarling;
  const report = createConsoleReporter(
    trace
      ? "TRACE example using temporary keys and a mock Lock Server."
      : undefined,
  );
  await run(initFromArchiveBytes, archive, report);
} catch (error) {
  console.error("Cedarling example failed", error);
  process.exitCode = 1;
}
