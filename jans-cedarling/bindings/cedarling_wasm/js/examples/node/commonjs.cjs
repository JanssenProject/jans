const { readFile } = require("node:fs/promises");
const { join } = require("node:path");

const { initFromArchiveBytes } = require("@janssenproject/cedarling_wasm");

const trace = process.argv.includes("--trace");

async function main() {
  const { createConsoleReporter } = await import("../shared/presentation.mjs");
  const { runCedarling } = await import("../shared/run-cedarling.mjs");
  const { runTraceDemo } = await import("../shared/run-trace.mjs");
  const archive = await readFile(
    join(__dirname, "../.build/policy-store.cjar"),
  );
  const run = trace ? runTraceDemo : runCedarling;
  const report = createConsoleReporter(
    trace
      ? "TRACE example using temporary keys and a mock Lock Server."
      : undefined,
  );
  await run(initFromArchiveBytes, archive, report);
}

main().catch((error) => {
  console.error(`${trace ? "TRACE" : "Cedarling"} example failed`, error);
  process.exitCode = 1;
});
