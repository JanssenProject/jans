import { initFromArchiveBytes } from "@janssenproject/cedarling_wasm";
import { createBrowserReporter } from "../../shared/presentation.mjs";
import { fetchArchive, runCedarling } from "../../shared/run-cedarling.mjs";
import { runTraceDemo } from "../../shared/run-trace.mjs";

const archiveUrl = new URL("../../.build/policy-store.cjar", import.meta.url);
const button = document.getElementById("authorize");
const traceButton = document.getElementById("trace");
const output = document.getElementById("result");
const results = document.getElementById("results");
let report = createBrowserReporter(results);

async function run(workflow) {
  const name = workflow === runTraceDemo ? "TRACE" : "Cedarling";
  button.disabled = true;
  traceButton.disabled = true;
  results.replaceChildren();
  report = createBrowserReporter(results);
  output.textContent = `Running ${name} example…`;
  output.dataset.state = "running";
  try {
    await workflow(
      initFromArchiveBytes,
      await fetchArchive(archiveUrl),
      report,
    );
    output.textContent = `${name} example finished`;
    output.dataset.state = "success";
  } catch (error) {
    console.error(`${name} example failed`, error);
    output.textContent = `${name} example failed`;
    output.dataset.state = "error";
  } finally {
    button.disabled = false;
    traceButton.disabled = false;
  }
}

button.addEventListener("click", () => run(runCedarling));
traceButton.addEventListener("click", () => run(runTraceDemo));
