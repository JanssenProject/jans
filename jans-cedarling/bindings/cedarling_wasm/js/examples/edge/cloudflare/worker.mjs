import { initFromArchiveBytes } from "@janssenproject/cedarling_wasm/edge";
import archive from "../../.build/policy-store.cjar";
import { runCedarling } from "../../shared/run-cedarling.mjs";
import { runTraceDemo } from "../../shared/run-trace.mjs";
import { TraceFixtureBusyError } from "../../shared/trace-fixture.mjs";

export default {
  async fetch(request, _env, ctx) {
    const path = new URL(request.url).pathname;
    if (path !== "/authorize" && path !== "/trace") {
      return new Response("Not found", { status: 404 });
    }
    const name = path === "/trace" ? "TRACE" : "Cedarling";
    try {
      const run = path === "/trace" ? runTraceDemo : runCedarling;
      const execution = run(initFromArchiveBytes, archive);
      if (path === "/trace") ctx.waitUntil(execution);
      const result = await execution;
      return Response.json(result);
    } catch (error) {
      if (error instanceof TraceFixtureBusyError) {
        return Response.json(
          { error: "TRACE example is already running" },
          { status: 409 },
        );
      }
      console.error(`${name} example failed`, error);
      return Response.json(
        { error: `${name} example failed` },
        { status: 500 },
      );
    }
  },
};
