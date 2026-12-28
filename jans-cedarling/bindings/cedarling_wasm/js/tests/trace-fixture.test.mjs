/** Verify the example transport's isolation and cleanup without loading WASM. */
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";

import { runTrace, runTraceDemo } from "../examples/shared/run-trace.mjs";
import {
  installTraceFixture,
  TraceFixtureBusyError,
} from "../examples/shared/trace-fixture.mjs";

const { trace: errorCatalog } = JSON.parse(
  await readFile(
    new URL(
      "../../../../../jans-lock/lock-server/service/src/test/resources/trace/errors.json",
      import.meta.url,
    ),
    "utf8",
  ),
);
const origin = "https://cedarling-trace.example.invalid";

async function submit(records) {
  const response = await fetch(`${origin}/audit/trace/bulk`, {
    method: "POST",
    headers: {
      authorization: "Bearer example-access-token",
      "content-type": "application/json",
    },
    body: JSON.stringify(records),
  });
  assert.equal(
    response.status,
    207,
    "Per-record TRACE outcomes must use HTTP 207",
  );
  return (await response.json()).results;
}

function assertError(result, error, reason) {
  assert.equal(
    result.accepted,
    false,
    "Rejected records must not be marked accepted",
  );
  assert.deepEqual(
    result.error,
    {
      error,
      error_description: errorCatalog.find((item) => item.id === error)
        .description,
      reason,
    },
    "Per-record errors must match Lock's published error catalog",
  );
}

test("TRACE rejection uses Lock's structured per-record error", async () => {
  const fixture = await installTraceFixture({ delivery: "reject" });
  try {
    const [result] = await submit([{ record_id: crypto.randomUUID() }]);
    assertError(result, "invalid_signature", "signature_mismatch");
  } finally {
    fixture.restore();
  }
});

test("TRACE fixture validates methods and client-credentials requests", async () => {
  const fixture = await installTraceFixture();
  try {
    const wrongMethod = await fetch(`${origin}/audit/trace/bulk`);
    assert.equal(wrongMethod.status, 405, "Bulk ingestion must require POST");
    assert.equal(
      wrongMethod.headers.get("allow"),
      "POST",
      "Method rejection must advertise POST",
    );
    const registration = await fetch(`${origin}/register`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({
        software_statement: fixture.config.CEDARLING_LOCK_SSA_JWT,
        token_endpoint_auth_method: "client_secret_basic",
        grant_types: ["client_credentials"],
        scope: "cedarling",
      }),
    });
    assert.equal(
      registration.status,
      200,
      "Expected SSA registration must succeed",
    );
    const token = (
      scope,
      authorization = `Basic ${btoa("example-client:example-secret")}`,
    ) =>
      fetch(`${origin}/token`, {
        method: "POST",
        headers: {
          authorization,
          "content-type": "application/x-www-form-urlencoded",
        },
        body: new URLSearchParams({ grant_type: "client_credentials", scope }),
      });
    assert.equal(
      (await token("https://jans.io/oauth/lock/trace.write", "Basic bad"))
        .status,
      401,
      "Wrong client credentials must be refused",
    );
    const insufficient = await token("https://jans.io/oauth/lock/log.write");
    assert.equal(
      insufficient.status,
      400,
      "Missing trace.write request must be refused",
    );
    assert.equal(
      (await insufficient.json()).error,
      "invalid_scope",
      "Missing scope must use the OAuth error",
    );
    const granted = await token("https://jans.io/oauth/lock/trace.write");
    assert.equal(
      granted.status,
      200,
      "TRACE scope and expected credentials must obtain a synthetic token",
    );
  } finally {
    fixture.restore();
  }
});

test("TRACE fixture delegates unrelated requests and refuses overlapping runs", async () => {
  const original = globalThis.fetch;
  const seen = [];
  const delegate = async (...arguments_) => {
    seen.push(arguments_);
    return new Response("unrelated");
  };
  globalThis.fetch = delegate;
  try {
    const fixture = await installTraceFixture();
    try {
      await assert.rejects(
        installTraceFixture(),
        (error) => error instanceof TraceFixtureBusyError,
        "Overlapping fixtures must not replace fetch",
      );
      const response = await fetch("https://unrelated.example.invalid/", {
        method: "POST",
        body: "preserved",
      });
      assert.equal(
        await response.text(),
        "unrelated",
        "Other origins must reach the previous fetch",
      );
      assert.deepEqual(
        seen,
        [
          [
            "https://unrelated.example.invalid/",
            { method: "POST", body: "preserved" },
          ],
        ],
        "Delegation must preserve fetch arguments",
      );
      const request = new Request("https://unrelated.example.invalid/", {
        method: "POST",
        body: "unconsumed",
      });
      await fetch(request, { headers: { "x-test": "kept" } });
      assert.equal(
        request.bodyUsed,
        false,
        "Inspecting another origin must not consume the caller's Request body",
      );
      assert.equal(
        await request.text(),
        "unconsumed",
        "Original request body must remain available",
      );
    } finally {
      fixture.restore();
    }
    assert.equal(
      globalThis.fetch,
      delegate,
      "Fixture must restore its immediate predecessor",
    );
  } finally {
    globalThis.fetch = original;
  }
});

test("TRACE demo restores fetch after initialization fails", async () => {
  const original = globalThis.fetch;
  await assert.rejects(
    runTraceDemo(async () => {
      throw new Error("initialization failed");
    }, new Uint8Array()),
    /initialization failed/,
    "Initialization error must reach the caller",
  );
  assert.equal(
    globalThis.fetch,
    original,
    "Initialization failure must restore fetch",
  );
});

test("TRACE demo awaits shutdown and frees the client after a reporter fails", async () => {
  const original = globalThis.fetch;
  const events = [];
  const result = {
    jsonString: () => '{"decision":true,"request_id":"test"}',
    free: () => events.push("result freed"),
  };
  const client = {
    authorize: async () => result,
    shutDown: async () => {
      await Promise.resolve();
      events.push("shutdown");
    },
    free: () => events.push("client freed"),
  };
  await assert.rejects(
    runTraceDemo(
      async () => client,
      new Uint8Array(),
      () => {
        throw new Error("report failed");
      },
    ),
    /report failed/,
    "Reporter error must reach the caller",
  );
  assert.deepEqual(
    events,
    ["result freed", "shutdown", "client freed"],
    "Results must be freed and shutdown awaited before freeing the client",
  );
  assert.equal(
    globalThis.fetch,
    original,
    "Reporter failure must restore fetch",
  );
});

function reportingClient(events) {
  let requests = 0;
  return {
    authorize: async () => {
      const request = ++requests;
      return {
        jsonString: () =>
          JSON.stringify({
            decision: request !== 2,
            request_id: `request-${request}`,
          }),
        free: () => events.push("result freed"),
      };
    },
    getLogsByRequestId: () => [],
    shutDown: async () => {
      await Promise.resolve();
      events.push("shutdown");
    },
    popLogs: () => {
      events.push("logs read");
      return [{ msg: "TRACE delivery finished" }];
    },
    drainMetrics: () => {
      events.push("metrics read");
      return {
        jsonString: () =>
          JSON.stringify({
            operational_stats: {
              "trace.accepted": 2,
              "authz.requests_total": 3,
            },
          }),
        free: () => events.push("snapshot freed"),
      };
    },
    free: () => events.push("client freed"),
  };
}

test("TRACE reports delivery after shutdown and releases its metrics snapshot", async () => {
  const events = [];
  let configuration;
  const results = await runTrace(
    async (config) => {
      configuration = config;
      return reportingClient(events);
    },
    new Uint8Array(),
    {},
    (record) => events.push(`reported ${record.label}`),
  );
  assert.deepEqual(
    results.find((record) => record.label === "TRACE delivery logs")?.value,
    [{ msg: "TRACE delivery finished" }],
    "The public result must include post-shutdown delivery logs",
  );
  assert.deepEqual(
    results.find((record) => record.label === "TRACE delivery counters")?.value,
    { "trace.accepted": 2 },
    "The public result must include TRACE counters without unrelated metrics",
  );
  assert.deepEqual(
    events.slice(-7),
    [
      "shutdown",
      "logs read",
      "reported TRACE delivery logs",
      "metrics read",
      "reported TRACE delivery counters",
      "snapshot freed",
      "client freed",
    ],
    "Delivery must finish before reporting, and both WASM allocations must be freed",
  );
  assert.equal(
    configuration.CEDARLING_METRICS_COLLECTION,
    "enabled",
    "The example must enable local delivery counters by default",
  );
  assert.equal(
    configuration.CEDARLING_LOCK_TELEMETRY_INTERVAL,
    0,
    "Local metrics must not enable periodic telemetry uploads",
  );
});

for (const scenario of [
  {
    name: "disabled",
    config: { CEDARLING_METRICS_COLLECTION: "disabled" },
    reason: "Local metrics collection is disabled",
  },
  {
    name: "owned by Lock telemetry",
    config: { CEDARLING_LOCK_TELEMETRY_INTERVAL: 10 },
    reason: "Lock telemetry owns the metrics collector",
  },
]) {
  test(`TRACE keeps results when metrics are ${scenario.name}`, async () => {
    const events = [];
    const client = reportingClient(events);
    const failure = new Error(scenario.reason);
    client.drainMetrics = () => {
      events.push("metrics read");
      throw failure;
    };
    const results = await runTrace(
      async () => client,
      new Uint8Array(),
      scenario.config,
    );
    assert.deepEqual(
      results
        .filter((record) => Object.hasOwn(record.value, "decision"))
        .map((record) => record.value.decision),
      [true, false, true],
      "Unavailable metrics must preserve the authorization results",
    );
    assert.ok(
      results.some((record) => record.label === "TRACE delivery logs"),
      "Unavailable metrics must preserve delivery logs",
    );
    assert.equal(
      results.find(
        (record) => record.label === "TRACE delivery counters unavailable",
      )?.value,
      String(failure),
      "The result must explain why local counters are unavailable",
    );
    assert.equal(
      results.some((record) => record.label === "TRACE delivery counters"),
      false,
      "Unavailable metrics must not produce counters",
    );
    assert.deepEqual(
      events.slice(-3),
      ["logs read", "metrics read", "client freed"],
      "The SDK must decide availability after delivery, and the client must be freed",
    );
  });
}

test("TRACE preserves shutdown failures when metrics are optional", async () => {
  const events = [];
  const failure = new Error("shutdown failed");
  const client = reportingClient(events);
  client.shutDown = async () => {
    throw failure;
  };
  await assert.rejects(
    runTrace(async () => client, new Uint8Array(), {}),
    (error) => error === failure,
    "A shutdown failure must reach the caller",
  );
  assert.deepEqual(
    events.slice(-1),
    ["client freed"],
    "The client must still be freed",
  );
  assert.ok(
    !events.includes("metrics read"),
    "Metrics must not be read after shutdown fails",
  );
});

test("TRACE preserves counter parsing failures and frees the snapshot", async () => {
  const events = [];
  const client = reportingClient(events);
  client.drainMetrics = () => ({
    jsonString: () => "invalid JSON",
    free: () => events.push("snapshot freed"),
  });
  await assert.rejects(
    runTrace(async () => client, new Uint8Array(), {}),
    SyntaxError,
    "Counter parsing failures must not become unavailable-metrics results",
  );
  assert.deepEqual(
    events.slice(-2),
    ["snapshot freed", "client freed"],
    "Parsing failures must release both allocations",
  );
});

test("TRACE preserves reporter failures for unavailable counters", async () => {
  const events = [];
  const failure = new Error("unavailable counters reporter failed");
  const client = reportingClient(events);
  client.drainMetrics = () => {
    throw new Error("metrics unavailable");
  };
  await assert.rejects(
    runTrace(
      async () => client,
      new Uint8Array(),
      {},
      (record) => {
        if (record.label === "TRACE delivery counters unavailable")
          throw failure;
      },
    ),
    (error) => error === failure,
    "A reporter failure must reach the caller even when counters are unavailable",
  );
  assert.equal(events.at(-1), "client freed", "The client must still be freed");
});

test("TRACE frees the snapshot and client when delivery reporting fails", async () => {
  const events = [];
  const failure = new Error("delivery reporting failed");
  await assert.rejects(
    runTrace(
      async () => reportingClient(events),
      new Uint8Array(),
      {},
      (record) => {
        if (record.label === "TRACE delivery counters") throw failure;
      },
    ),
    (error) => error === failure,
    "The original reporting error must reach the caller",
  );
  assert.deepEqual(
    events.slice(-2),
    ["snapshot freed", "client freed"],
    "A reporter failure must release both WASM allocations",
  );
});

test("TRACE preserves the authorization error when shutdown also fails", async () => {
  const events = [];
  const failure = new Error("authorization failed");
  const client = reportingClient(events);
  client.authorize = async () => {
    throw failure;
  };
  client.shutDown = async () => {
    events.push("shutdown");
    throw new Error("shutdown failed");
  };
  await assert.rejects(
    runTrace(
      async () => client,
      new Uint8Array(),
      {},
      () => {
        events.push("unexpected report");
      },
    ),
    (error) => error === failure,
    "Cleanup must not replace the original authorization error",
  );
  assert.deepEqual(
    events,
    ["shutdown", "client freed"],
    "Failure cleanup must attempt shutdown, free the client, and avoid reporting",
  );
});
