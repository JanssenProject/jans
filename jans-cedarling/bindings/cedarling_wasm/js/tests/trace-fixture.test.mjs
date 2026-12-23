/** Verify the example transport's isolation and cleanup without loading WASM. */
import assert from "node:assert/strict";
import { sign } from "node:crypto";
import { readFile } from "node:fs/promises";
import test from "node:test";

import { runTrace, runTraceDemo } from "../examples/shared/run-trace.mjs";
import { canonicalJson } from "./fixtures/canonical-json.mjs";
import {
  digest,
  installTraceFixture,
} from "../examples/shared/trace-fixture.mjs";

// Start with Lock's own authorization-decision fixture, then sign it with our test key.
const assertion = JSON.parse(
  await readFile(
    new URL(
      "../../../../../jans-lock/lock-server/service/src/test/resources/trace/assertions/valid-authorization-decision.json",
      import.meta.url,
    ),
    "utf8",
  ),
);
const { trace: errorCatalog } = JSON.parse(
  await readFile(
    new URL(
      "../../../../../jans-lock/lock-server/service/src/test/resources/trace/errors.json",
      import.meta.url,
    ),
    "utf8",
  ),
);
const zeroHash = `sha256:${"0".repeat(64)}`;
const origin = "https://cedarling-trace.example.invalid";

async function signedRecord(fixture, change = () => {}) {
  const record = structuredClone(assertion);
  delete record.signature;
  delete record.parent_record_ids;
  record.producer = "javascript-trace-example";
  record.kid = fixture.config.CEDARLING_TRACE_SIGNING_KID;
  record.record_id = crypto.randomUUID();
  record.trace.signed_at = Math.floor(Date.now() / 1000);
  Object.assign(record.trace.policy, {
    policy_store_id: "abc123def456",
    policy_store_version: "1.0.0",
    bundle_hash: await digest(new Uint8Array()),
  });
  Object.assign(record.producer_chain, {
    producer_id: record.producer,
    producer_chain_id: "unit-test-chain",
    sequence_number: 1,
    prev_record_hash: zeroHash,
  });
  change(record);
  record.signature = sign(
    null,
    Buffer.from(canonicalJson(record)),
    fixture.config.CEDARLING_TRACE_SIGNING_KEY_PEM,
  ).toString("base64url");
  return record;
}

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
    const record = await signedRecord(fixture);
    const [result] = await submit([record]);
    assertError(result, "invalid_signature", "signature_mismatch");
  } finally {
    fixture.restore();
  }
});

test("TRACE identical replay preserves its original receipt", async () => {
  const fixture = await installTraceFixture();
  try {
    const record = await signedRecord(fixture);
    const [first] = await submit([record]);
    assert.equal(first.accepted, true, "First signed record must be accepted");
    assert.equal(
      first.producer_id,
      record.producer,
      "Acceptance must identify the producer",
    );
    assert.equal(
      first.record_id,
      record.record_id,
      "Acceptance must identify the signed record",
    );
    assert.equal(
      first.content_digest,
      await digest(new TextEncoder().encode(canonicalJson(record))),
      "Receipt digest must cover the complete signed assertion",
    );
    assert.equal(
      first.receipt_sequence,
      1,
      "First acceptance must allocate one receipt",
    );
    assert.match(
      first.received_at,
      /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/,
      "Receipt timestamp must use Lock's millisecond UTC format",
    );
    const [replay] = await submit([record]);
    assert.equal(
      replay.accepted,
      true,
      "An identical retry must remain accepted",
    );
    assert.equal(
      replay.idempotent_replay,
      true,
      "An identical retry must be marked as a replay",
    );
    assert.equal(
      replay.receipt_sequence,
      first.receipt_sequence,
      "Replay must retain its receipt sequence",
    );
    assert.equal(
      replay.received_at,
      first.received_at,
      "Replay must retain its receipt timestamp",
    );
    assert.equal(
      fixture.records.length,
      1,
      "Replay must not duplicate stored assertions",
    );
    const successor = await signedRecord(fixture, (item) => {
      item.producer_chain.sequence_number = 2;
      item.producer_chain.prev_record_hash = first.content_digest;
    });
    const [next] = await submit([successor]);
    assert.equal(
      next.receipt_sequence,
      2,
      "Replay must not consume another receipt sequence",
    );
  } finally {
    fixture.restore();
  }
});

test("TRACE reusing a record identity with different signed content conflicts", async () => {
  const fixture = await installTraceFixture();
  try {
    const original = await signedRecord(fixture);
    await submit([original]);
    const changed = await signedRecord(fixture, (record) => {
      record.record_id = original.record_id;
      record.trace.event.decision.outcome = "DENY";
    });
    const [result] = await submit([changed]);
    assertError(result, "record_conflict", "digest_mismatch");
    assert.equal(
      fixture.records.length,
      1,
      "Conflict must preserve the original stored record",
    );
  } finally {
    fixture.restore();
  }
});

test("TRACE producer, key, and signature errors retain Lock's reason codes", async () => {
  const fixture = await installTraceFixture();
  try {
    const foreign = await signedRecord(fixture, (record) => {
      record.producer = "other-producer";
      record.producer_chain.producer_id = record.producer;
    });
    assertError(
      (await submit([foreign]))[0],
      "producer_not_allowed",
      "producer_not_allowed",
    );
    const unknownKey = await signedRecord(fixture, (record) => {
      record.kid = "unregistered-key";
    });
    assertError(
      (await submit([unknownKey]))[0],
      "unknown_producer_key",
      "key_not_registered",
    );
    const malformedSignature = await signedRecord(fixture);
    malformedSignature.signature = "bad";
    assertError(
      (await submit([malformedSignature]))[0],
      "invalid_signature",
      "signature_format",
    );
    assert.equal(
      fixture.records.length,
      0,
      "Admission errors must not store assertions",
    );
  } finally {
    fixture.restore();
  }
});

test("TRACE bulk replies retain per-item errors and continue with valid records", async () => {
  const fixture = await installTraceFixture();
  try {
    const bad = await signedRecord(fixture);
    bad.trace.event.decision.outcome = "DENY";
    const good = await signedRecord(fixture);
    const results = await submit([bad, good]);
    assert.equal(
      results[0].index,
      0,
      "Rejected item must keep its request position",
    );
    assertError(results[0], "invalid_signature", "signature_mismatch");
    assert.equal(
      results[1].index,
      1,
      "Accepted item must keep its request position",
    );
    assert.equal(
      results[1].accepted,
      true,
      "One rejection must not abort other items",
    );
    assert.equal(
      fixture.records.length,
      1,
      "Only the valid record may be stored",
    );
  } finally {
    fixture.restore();
  }
});

test("TRACE FIRST_OBSERVED chains require a valid genesis", async () => {
  const fixture = await installTraceFixture();
  try {
    const unknown = await signedRecord(fixture, (record) => {
      record.producer_chain.sequence_number = 2;
      record.producer_chain.prev_record_hash = `sha256:${"1".repeat(64)}`;
    });
    assertError(
      (await submit([unknown]))[0],
      "chain_not_registered",
      "not_registered",
    );
    const badGenesis = await signedRecord(fixture, (record) => {
      record.producer_chain.prev_record_hash = `sha256:${"1".repeat(64)}`;
    });
    assertError(
      (await submit([badGenesis]))[0],
      "invalid_genesis",
      "genesis_hash",
    );
    const badSuccessor = await signedRecord(fixture, (record) => {
      record.producer_chain.sequence_number = 2;
    });
    assertError(
      (await submit([badSuccessor]))[0],
      "invalid_genesis",
      "sentinel_on_non_genesis",
    );
    assert.equal(
      fixture.records.length,
      0,
      "Invalid genesis attempts must not register or store records",
    );
  } finally {
    fixture.restore();
  }
});

test("TRACE chain gaps and broken links are accepted with flags", async () => {
  const fixture = await installTraceFixture();
  try {
    const genesis = await signedRecord(fixture);
    const [first] = await submit([genesis]);
    const second = await signedRecord(fixture, (record) => {
      record.producer_chain.sequence_number = 2;
      record.producer_chain.prev_record_hash = first.content_digest;
    });
    const secondHash = await digest(
      new TextEncoder().encode(canonicalJson(second)),
    );
    const third = await signedRecord(fixture, (record) => {
      record.producer_chain.sequence_number = 3;
      record.producer_chain.prev_record_hash = secondHash;
    });
    const [gap] = await submit([third]);
    assert.equal(
      gap.accepted,
      true,
      "A registered chain's out-of-order record must be accepted",
    );
    assert.equal(
      gap.coverage_gap_flag,
      true,
      "Missing predecessor must set coverage_gap_flag",
    );
    assert.equal(
      gap.chain_link_failure_flag,
      false,
      "A missing predecessor is not a proven broken link",
    );
    await submit([second]);
    const [repaired] = await submit([third]);
    assert.equal(
      repaired.coverage_gap_flag,
      false,
      "Later predecessor must repair coverage",
    );
    assert.equal(
      repaired.chain_link_failure_flag,
      false,
      "A matching predecessor must preserve chain integrity",
    );
    const broken = await signedRecord(fixture, (record) => {
      record.producer_chain.sequence_number = 4;
      record.producer_chain.prev_record_hash = first.content_digest;
    });
    const [flagged] = await submit([broken]);
    assert.equal(
      flagged.accepted,
      true,
      "Broken predecessor links must be flagged rather than rejected",
    );
    assert.equal(
      flagged.chain_link_failure_flag,
      true,
      "Wrong predecessor digest must set chain_link_failure_flag",
    );
    assert.equal(
      flagged.coverage_gap_flag,
      false,
      "An existing predecessor must not be called a gap",
    );
  } finally {
    fixture.restore();
  }
});

test("TRACE collectors accept external policy stores without imposing the example's archive", async () => {
  const fixture = await installTraceFixture();
  try {
    const external = await signedRecord(fixture, (record) => {
      Object.assign(record.trace.policy, {
        policy_store_id: "external-store",
        policy_store_version: "9.0.0",
        bundle_hash: `sha256:${"f".repeat(64)}`,
      });
    });
    const [result] = await submit([external]);
    assert.equal(
      result.accepted,
      true,
      "A collector need not distribute the producer's policy store",
    );
    assert.equal(
      result.policy_mismatch_flag,
      false,
      "Unserved policy stores must not be marked mismatched",
    );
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
        /already running/,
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

for (const outcome of [
  "success",
  "initialization failure",
  "reporting failure",
]) {
  test(`TRACE queues overlapping demos after ${outcome}`, async () => {
    const original = globalThis.fetch;
    const started = Promise.withResolvers();
    const release = Promise.withResolvers();
    const events = [];
    const failure = new Error(outcome);
    let firstFetch;
    let secondFetch;
    const first = runTraceDemo(
      async () => {
        firstFetch = globalThis.fetch;
        events.push("first initialized");
        started.resolve();
        await release.promise;
        if (outcome === "initialization failure") throw failure;
        return reportingClient(events);
      },
      new Uint8Array(),
      () => {
        if (outcome === "reporting failure") throw failure;
      },
    ).finally(() => events.push("first settled"));
    await started.promise;
    const second = runTraceDemo(async () => {
      secondFetch = globalThis.fetch;
      events.push("second initialized");
      return reportingClient(events);
    }, new Uint8Array());
    const completed = Promise.allSettled([first, second]);
    await Promise.resolve();
    const initializedEarly = events.includes("second initialized");
    release.resolve();
    const results = await completed;

    assert.equal(
      initializedEarly,
      false,
      "A queued demo must wait for the active demo to finish",
    );
    assert.deepEqual(
      results.map((result) => result.status),
      [outcome === "success" ? "fulfilled" : "rejected", "fulfilled"],
      "Each demo must retain its own outcome without blocking the next run",
    );
    if (outcome === "success") {
      assert.notEqual(
        results[0].value,
        results[1].value,
        "Queued demos must return separate result collections",
      );
      assert.notEqual(
        results[0].value.at(-1).value,
        results[1].value.at(-1).value,
        "Each demo must report its own mock acceptance collection",
      );
    } else {
      assert.equal(
        results[0].reason,
        failure,
        "Queue recovery must preserve the original failure",
      );
    }
    assert.ok(
      events.indexOf("first settled") < events.indexOf("second initialized"),
      "The complete first lifecycle must finish before the second initializes",
    );
    assert.notEqual(
      firstFetch,
      secondFetch,
      "Queued demos must install independent fixture transports",
    );
    assert.equal(
      globalThis.fetch,
      original,
      "The queue must restore fetch after both demos finish",
    );
  });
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
