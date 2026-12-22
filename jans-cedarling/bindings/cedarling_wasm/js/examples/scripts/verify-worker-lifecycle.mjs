import assert from "node:assert/strict";
import { once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import { build } from "esbuild";
import { createTestHarness, unstable_readConfig } from "wrangler";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");

export async function verifyWorkerLifecycle() {
  const temporary = await mkdtemp(
    join(tmpdir(), "cedarling-worker-lifecycle-"),
  );
  const entered = Promise.withResolvers();
  const release = Promise.withResolvers();
  const barrier = createServer(async (_request, response) => {
    entered.resolve();
    await release.promise;
    response.end("released");
  });
  const requests = [];
  let server;
  try {
    barrier.listen(0, "127.0.0.1");
    await once(barrier, "listening");
    const barrierUrl = `http://127.0.0.1:${barrier.address().port}/`;
    const bundle = join(temporary, "worker.mjs");
    // Stub Cedarling to hold initialization on real I/O; exercise the shipped Worker and queue.
    await build({
      stdin: {
        contents: `
import worker from ${JSON.stringify(resolve(root, "edge/cloudflare/worker.mjs"))};
import { state } from "lifecycle-sdk";
export default {
  fetch(request, env, ctx) {
    if (new URL(request.url).pathname === "/state") return Response.json(state);
    state.requests++;
    const result = worker.fetch(request, env, ctx);
    if (new URL(request.url).searchParams.has("end")) {
      result.catch(() => {});
      return new Response("request ended", { status: 202 });
    }
    return result;
  },
};`,
        resolveDir: root,
      },
      outfile: bundle,
      bundle: true,
      format: "esm",
      platform: "browser",
      loader: { ".cjar": "binary" },
      plugins: [
        {
          name: "lifecycle-sdk",
          setup(builder) {
            builder.onResolve(
              {
                filter:
                  /^(?:lifecycle-sdk|@janssenproject\/cedarling_wasm\/edge)$/,
              },
              () => ({ path: "lifecycle-sdk", namespace: "fixture" }),
            );
            builder.onLoad({ filter: /.*/, namespace: "fixture" }, () => ({
              contents: `
export const state = { requests: 0, initialized: 0, freed: 0 };
export async function initFromArchiveBytes() {
  if (++state.initialized === 1) await (await fetch(${JSON.stringify(barrierUrl)})).text();
  return {
    authorize: async () => ({
      jsonString: () => JSON.stringify({ decision: true, request_id: crypto.randomUUID() }),
      free() {},
    }),
    getLogsByRequestId: () => [],
    shutDown: async () => {},
    popLogs: () => [],
    drainMetrics: () => ({ jsonString: () => '{"operational_stats":{}}', free() {} }),
    free() { state.freed++; },
  };
}`,
            }));
          },
        },
      ],
    });
    const config = unstable_readConfig({
      config: resolve(root, "edge/cloudflare/wrangler.jsonc"),
    });
    server = createTestHarness({
      root: temporary,
      workers: [
        {
          config: {
            name: "cedarling-worker-lifecycle",
            main: bundle,
            compatibility_date: config.compatibility_date,
            compatibility_flags: config.compatibility_flags,
          },
        },
      ],
    });
    await server.listen();
    const request = (path) => {
      const pending = server.fetch(path, {
        signal: AbortSignal.timeout(10_000),
      });
      pending.catch(() => {});
      requests.push(pending);
      return pending;
    };
    const first = request("/trace");
    await Promise.race([
      entered.promise,
      first.then(() => assert.fail("The first demo must wait for the barrier")),
    ]).catch((error) => {
      throw new Error("The first demo did not reach the I/O barrier", {
        cause: error,
      });
    });
    const ended = await request("/trace?end=1");
    assert.equal(
      ended.status,
      202,
      "The queued request must end before release",
    );
    await ended.text();
    const third = request("/trace");
    const deadline = Date.now() + 10_000;
    let state;
    do {
      state = await (await request("/state")).json();
      if (state.requests === 3) break;
      await new Promise((resolveWait) => setTimeout(resolveWait, 10));
    } while (Date.now() < deadline);
    assert.equal(
      state.requests,
      3,
      "All three demos must enter before release",
    );
    assert.equal(
      state.initialized,
      1,
      "Queued demos must not initialize early",
    );
    release.resolve();
    const resumed = await Promise.all([first, third]).catch((error) => {
      throw new Error("The TRACE queue did not resume after a request ended", {
        cause: error,
      });
    });
    for (const response of resumed) {
      assert.equal(
        response.status,
        200,
        "A completed request must retain HTTP 200",
      );
      assert.ok(
        Array.isArray(await response.json()),
        "The demo must return results",
      );
    }
    state = await (await request("/state")).json();
    assert.equal(
      state.freed,
      3,
      "The ended request must not block cleanup or later demos",
    );
  } catch (error) {
    server?.debug();
    throw error;
  } finally {
    release.resolve();
    if (server) await server.close();
    barrier.closeAllConnections();
    await new Promise((resolveClose, reject) => {
      barrier.close((error) => (error ? reject(error) : resolveClose()));
    });
    await Promise.allSettled(requests);
    await rm(temporary, { recursive: true, force: true });
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  await verifyWorkerLifecycle();
}
