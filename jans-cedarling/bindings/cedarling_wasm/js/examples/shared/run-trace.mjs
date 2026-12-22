import { installTraceFixture } from "./trace-fixture.mjs";

let demoQueue = Promise.resolve();

/** Run TRACE with caller-supplied Lock/SSA/key configuration. Never logs credentials. */
export async function runTrace(
  initFromArchiveBytes,
  archive,
  config,
  onResult = () => {},
) {
  const configuration = {
    CEDARLING_APPLICATION_NAME: "javascript-trace-example",
    CEDARLING_LOG_TYPE: "memory",
    CEDARLING_LOG_LEVEL: "INFO",
    CEDARLING_LOG_TTL: 120,
    CEDARLING_METRICS_COLLECTION: "enabled",
    CEDARLING_JWT_SIG_VALIDATION: "disabled",
    CEDARLING_JWT_STATUS_VALIDATION: "disabled",
    CEDARLING_LOCK: "enabled",
    CEDARLING_LOCK_TELEMETRY_INTERVAL: 0,
    CEDARLING_TRACE: "enabled",
    CEDARLING_TRACE_TRANSPORT: "rest",
    CEDARLING_TRACE_BULK_MAX_RECORDS: 2,
    CEDARLING_HTTP_REQUEST_TIMEOUT: 2,
    CEDARLING_HTTP_REQUEST_MAX_RETRIES: 0,
    ...config,
  };
  const records = [];
  const report = (label, value) => {
    const record = { section: "TRACE", label, value };
    records.push(record);
    onResult(record);
  };
  let cedarling;
  let failed = false;
  try {
    cedarling = await initFromArchiveBytes(
      configuration,
      new Uint8Array(archive),
    );
    const trace = {
      execution_id: crypto.randomUUID(),
      execution_authority: "https://example.invalid",
      workload_id: "javascript-example",
    };
    for (const [label, document, withTrace] of [
      ["Allowed request", "document-1", true],
      ["Denied request", "document-2", true],
      ["Request without TRACE context", "document-1", false],
    ]) {
      const result = await cedarling.authorize(
        JSON.stringify({
          principal: {
            cedar_entity_mapping: { entity_type: "Example::User", id: "alice" },
          },
          action: 'Example::Action::"Read"',
          resource: {
            cedar_entity_mapping: {
              entity_type: "Example::Document",
              id: document,
            },
          },
          context: {},
          ...(withTrace && { options: { trace } }),
        }),
      );
      let value;
      try {
        value = JSON.parse(result.jsonString());
      } finally {
        result.free();
      }
      report(label, value);
      report(`${label} logs`, cedarling.getLogsByRequestId(value.request_id));
    }
  } catch (error) {
    failed = true;
    throw error;
  } finally {
    if (cedarling) {
      try {
        await cedarling.shutDown();
        if (!failed) {
          report("TRACE delivery logs", cedarling.popLogs());
          if (configuration.CEDARLING_METRICS_COLLECTION === "enabled") {
            const snapshot = cedarling.drainMetrics();
            try {
              const metrics = JSON.parse(
                snapshot.jsonString(),
              ).operational_stats;
              report(
                "TRACE delivery counters",
                Object.fromEntries(
                  Object.entries(metrics).filter(([name]) =>
                    name.startsWith("trace."),
                  ),
                ),
              );
            } finally {
              snapshot.free();
            }
          }
        }
      } catch (error) {
        if (!failed) throw error;
      } finally {
        cedarling.free();
      }
    }
  }
  return records;
}

/** Self-contained demo: real Cedarling signing, in-memory mock Lock acceptance. */
export async function runTraceDemo(
  initFromArchiveBytes,
  archive,
  onResult = () => {},
  fixtureOptions,
) {
  // The mock replaces global fetch, so queue the complete install/run/restore lifecycle.
  const execution = demoQueue.then(() =>
    executeTraceDemo(initFromArchiveBytes, archive, onResult, fixtureOptions),
  );
  demoQueue = execution.catch(() => {});
  return execution;
}

async function executeTraceDemo(
  initFromArchiveBytes,
  archive,
  onResult,
  fixtureOptions,
) {
  const fixture = await installTraceFixture(fixtureOptions);
  try {
    const results = await runTrace(
      initFromArchiveBytes,
      archive,
      fixture.config,
      onResult,
    );
    const acceptance = {
      section: "TRACE",
      label: "Records accepted by mock Lock",
      value: fixture.records,
    };
    results.push(acceptance);
    onResult(acceptance);
    return results;
  } finally {
    fixture.restore();
  }
}
