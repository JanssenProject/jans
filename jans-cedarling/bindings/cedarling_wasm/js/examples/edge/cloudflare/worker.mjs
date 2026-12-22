import { initFromArchiveBytes } from "@janssenproject/cedarling_wasm/edge";
import archive from "../../.build/policy-store.cjar";
import { runCedarling } from "../../shared/run-cedarling.mjs";
import { runTraceDemo } from "../../shared/run-trace.mjs";

export default {
  async fetch(request) {
    const path = new URL(request.url).pathname;
    if (path !== "/authorize" && path !== "/trace") {
      return new Response("Not found", { status: 404 });
    }
    try {
      const run = path === "/trace" ? runTraceDemo : runCedarling;
      const result = await run(initFromArchiveBytes, archive);
      return Response.json(result);
    } catch (error) {
      console.error("Cedarling example failed", error);
      return Response.json(
        { error: "Cedarling example failed" },
        { status: 500 },
      );
    }
  },
};
