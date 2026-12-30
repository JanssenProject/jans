import { readFile } from "node:fs/promises";

import { initFromArchiveBytes } from "@janssenproject/cedarling_wasm";
import { createConsoleReporter } from "../shared/presentation.mjs";
import { runCedarling } from "../shared/run-cedarling.mjs";
import { runTraceDemo } from "../shared/run-trace.mjs";

const trace = process.argv.includes("--trace");

try {
  const archive = await readFile(
    new URL("../.build/policy-store.cjar", import.meta.url),
  );
  const run = trace ? runTraceDemo : runCedarling;
  const report = createConsoleReporter(
    trace
      ? "TRACE example using temporary keys and a mock Lock Server."
      : undefined,
  );
  await run(initFromArchiveBytes, archive, report);
} catch (error) {
  console.error(`${trace ? "TRACE" : "Cedarling"} example failed`, error);
  process.exitCode = 1;
}
