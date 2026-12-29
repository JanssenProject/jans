/** Shared TRACE consumer assertions for installed Node, browser and Worker entries. */
import { runTrace } from "../examples/shared/run-trace.mjs";
import { canonicalJson } from "./fixtures/canonical-json.mjs";
import {
  digest,
  installTraceFixture,
  TraceFixtureBusyError,
} from "../examples/shared/trace-fixture.mjs";

function check(condition, message) {
  if (!condition) throw new Error(message);
}

export function traceResult(results, label) {
  const record = results.find((item) => item.label === label);
  check(record !== undefined, `Missing TRACE result: ${label}`);
  return record.value;
}

export function assertTraceRecords(
  results,
  accepted = traceResult(results, "Records accepted by mock Lock"),
) {
  const get = (label) => traceResult(results, label);
  const cases = [
    ["Allowed request", true],
    ["Denied request", false],
    ["Request without TRACE context", true],
  ];
  const requests = cases.map(([label, decision]) => {
    const result = get(label);
    check(
      result.decision === decision,
      `${label}: TRACE must preserve authorization`,
    );
    check(
      result.response.diagnostics.errors.length === 0,
      `${label}: no policy errors`,
    );
    const log = get(`${label} logs`).find(
      (entry) => entry.log_kind === "Decision",
    );
    check(
      log?.request_id === result.request_id,
      `${label}: request ID must correlate`,
    );
    check(
      log.policystore_id === "abc123def456" &&
        log.policystore_version === "1.0.0",
      `${label}: decision log must identify the evaluated policy release`,
    );
    const expected =
      label === "Request without TRACE context"
        ? "not_emitted_missing_context"
        : "emitted";
    check(
      log.trace_record_status === expected,
      `${label}: expected ${expected}, got ${log.trace_record_status}`,
    );
    return { result, log };
  });
  check(
    Array.isArray(accepted) && accepted.length === 2,
    "Mock Lock must receive exactly two verified records",
  );
  const counters = get("TRACE delivery counters");
  check(
    counters["trace.accepted"] === 2 &&
      (counters["trace.rejected"] ?? 0) === 0 &&
      (counters["trace.dropped"] ?? 0) === 0,
    "Reported delivery counters must confirm both acceptances",
  );
  get("TRACE delivery logs");
  for (const { log } of requests) {
    check(
      log.bundle_hash === accepted[0].trace.policy.bundle_hash,
      "Decision log archive hash must match the signed record, including requests without TRACE context",
    );
  }
  for (const [index, record] of accepted.entries()) {
    check(
      record.record_id === requests[index].result.request_id,
      "Signed record ID must match request ID",
    );
    check(
      record.trace.event.decision.outcome === (index === 0 ? "ALLOW" : "DENY"),
      "Signed outcome must match the decision",
    );
    check(
      record.trace.trace_execution_id === accepted[0].trace.trace_execution_id,
      "Decisions must share the execution ID",
    );
    check(
      record.producer_chain.sequence_number === index + 1,
      "Producer chain must preserve decision order",
    );
  }
}

export const traceCases = ["accept", "reject", "unavailable"];

export async function runTraceTest(initFromArchiveBytes, delivery, archive) {
  check(
    traceCases.includes(delivery),
    `Unknown TRACE delivery case: ${delivery}`,
  );
  const original = globalThis.fetch;
  const fixture = await installTraceFixture({ delivery });
  try {
    const results = await runTrace(
      initFromArchiveBytes,
      archive,
      fixture.config,
    );
    const logs = traceResult(results, "TRACE delivery logs");
    const metrics = traceResult(results, "TRACE delivery counters");
    check(
      !logs.some((entry) => entry.msg?.includes("cannot be read")),
      "TRACE delivery must not fail while parsing a mock response",
    );
    check(
      fixture.requests.includes("/register") &&
        fixture.requests.includes("/token"),
      "WASM must register through SSA/DCR",
    );
    check(
      fixture.requests.includes("/audit/trace/bulk"),
      "Cedarling must attempt delivery",
    );
    check(
      fixture.requests.includes("/.well-known/govops-trace-configuration"),
      "Cedarling must discover the GovOps TRACE endpoint",
    );
    if (delivery === "accept") {
      assertTraceRecords(results, fixture.records);
      check(
        metrics["trace.accepted"] === 2,
        "Cedarling must count both mock acceptances",
      );
      check(
        (metrics["trace.rejected"] ?? 0) === 0 &&
          (metrics["trace.dropped"] ?? 0) === 0,
        "Accepted records must not be counted as rejected or dropped",
      );
      const archiveHash = await digest(archive);
      for (const record of fixture.records) {
        check(
          record.trace.policy.policy_store_id === "abc123def456" &&
            record.trace.policy.policy_store_version === "1.0.0",
          "Example records must identify the loaded policy release",
        );
        check(
          record.trace.policy.bundle_hash === archiveHash,
          "Each signed archive hash must match loaded bytes",
        );
      }
      check(
        fixture.records[0].producer_chain.prev_record_hash ===
          `sha256:${"0".repeat(64)}`,
        "Example genesis must use the zero-hash sentinel",
      );
      const first = fixture.records[0];
      const firstHash = await digest(
        new TextEncoder().encode(canonicalJson(first)),
      );
      check(
        fixture.records[1].producer_chain.prev_record_hash === firstHash,
        "Example successor must link to the signed predecessor",
      );
      check(
        fixture.records[1].producer_chain.producer_chain_id ===
          first.producer_chain.producer_chain_id,
        "Example records must share a producer chain",
      );
      const changed = structuredClone(fixture.records[0]);
      changed.trace.event.decision.outcome = "DENY";
      check(
        !(await fixture.verify(changed)),
        "Fixture must reject a tampered signed record",
      );
    } else {
      check(
        (metrics["trace.accepted"] ?? 0) === 0,
        "Failed delivery must not count acceptance",
      );
      if (delivery === "reject") {
        check(
          metrics["trace.rejected"] === 2,
          "Cedarling must count both per-record rejections",
        );
        check(
          logs.some((entry) =>
            entry.msg?.includes(
              "error: invalid_signature, reason: signature_mismatch",
            ),
          ),
          "Emitter must retain Lock's rejection ID and reason",
        );
      } else {
        check(
          metrics["trace.dropped"] === 2 &&
            (metrics["trace.rejected"] ?? 0) === 0,
          "HTTP 503 must count both records as dropped, not rejected",
        );
        check(
          logs.some((entry) =>
            entry.msg?.includes("TRACE records are dropped"),
          ),
          "Delivery logs must report the dropped records",
        );
      }
      check(
        fixture.records.length === 0,
        "Failed delivery must produce no mock acceptance",
      );
      check(
        results.find((item) => item.label === "Allowed request").value
          .decision === true,
        "Delivery failure must preserve ALLOW",
      );
      check(
        results.find((item) => item.label === "Denied request").value
          .decision === false,
        "Delivery failure must preserve DENY",
      );
    }
    let overlap;
    try {
      await installTraceFixture();
    } catch (error) {
      overlap = error;
    }
    check(
      overlap instanceof TraceFixtureBusyError,
      "Overlapping fixtures must be refused",
    );
  } finally {
    fixture.restore();
  }
  check(globalThis.fetch === original, "TRACE fixture must restore fetch");
}
