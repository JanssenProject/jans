import initWasm, { init, Cedarling } from '@janssenproject/cedarling_wasm';
import { TraceContext, isConfigSecretsKey, isTraceEnabled, withStoredSecrets } from './traceSetupService';
import { withEvidenceLock } from './traceEvidenceService';

type CedarlingConfig = Record<string, unknown>;
type Runtime = { key: string; config: CedarlingConfig; instance: Promise<Cedarling>; borrowers: number };
type LogEntry = { id?: string; msg?: string; level?: string; trace_record_status?: string };

export type TraceStatus = {
  executionId?: string;
  recordStatus?: string;
  issues: string[];
  counters: Record<string, number>;
  hints: string[];
  evidenceError?: string;
};

let runtime: Runtime | null = null;
let wasmReady: Promise<unknown> | null = null;
let seenLogIds = new Set<string>();
let traceCounters: Record<string, number> = {};


const ensureWasm = () =>
  (wasmReady ??= initWasm().catch((err) => {
    wasmReady = null;
    throw err;
  }));

const loadSavedConfig = (): Promise<CedarlingConfig | undefined> =>
  new Promise((resolve) =>
    chrome.storage.local.get(['cedarlingConfig'], (result) => resolve(result?.cedarlingConfig?.[0]))
  );

const shutDownCedarling = async (): Promise<void> => {
  const current = runtime;
  runtime = null;
  seenLogIds = new Set();
  traceCounters = {};
  if (current && !current.borrowers) await stopRuntime(current);
};

const stopRuntime = async (current: Runtime): Promise<void> => {
  try {
    await (await current.instance).shutDown();
  } catch {
    // The instance never started or is already stopped.
  }
};

type BorrowedCedarling = { instance: Cedarling; config: CedarlingConfig; release: () => void };

export const getCedarling = async (): Promise<BorrowedCedarling | null> => {
  const config = await withEvidenceLock(async () => {
    const saved = await loadSavedConfig();
    return saved ? withStoredSecrets(saved) : null;
  });
  if (!config) return null;
  const key = JSON.stringify(config);
  if (runtime?.key !== key) {
    const previous = shutDownCedarling();
    const instance = previous.then(ensureWasm).then(() => init(config));
    const created: Runtime = { key, config, instance, borrowers: 0 };
    runtime = created;
    instance.catch(() => {
      if (runtime === created) runtime = null;
    });
  }
  const current = runtime as Runtime;
  // Reserve before awaiting initialization: storage can change while it is pending.
  current.borrowers++;
  let released = false;
  const release = () => {
    if (released) return;
    released = true;
    if (--current.borrowers === 0 && runtime !== current) void stopRuntime(current);
  };
  try {
    return { instance: await current.instance, config: current.config, release };
  } catch (err) {
    release();
    throw err;
  }
};

if (typeof chrome !== 'undefined' && chrome.storage?.onChanged) {
  chrome.storage.onChanged.addListener((changes, area) => {
    if (area === 'local' && Object.keys(changes).some((key) => key === 'cedarlingConfig' || isConfigSecretsKey(key))) {
      void shutDownCedarling();
    }
  });
}
if (typeof window !== 'undefined') {
  window.addEventListener('pagehide', () => void shutDownCedarling());
}

const isMemoryLog = (config: CedarlingConfig) => String(config.CEDARLING_LOG_TYPE ?? '').toLowerCase() === 'memory';
const isMetricsEnabled = (config: CedarlingConfig) =>
  String(config.CEDARLING_METRICS_COLLECTION ?? '').toLowerCase() === 'enabled';

const traceRecordStatus = (instance: Cedarling, requestId: string): string | undefined =>
  (instance.getLogsByRequestIdAndTag(requestId, 'Decision') as LogEntry[]).find((l) => l.trace_record_status)
    ?.trace_record_status;

const newTraceIssues = (instance: Cedarling): string[] => {
  const issues: string[] = [];
  for (const level of ['ERROR', 'WARN']) {
    for (const entry of instance.getLogsByTag(level) as LogEntry[]) {
      if (!entry.msg?.includes('TRACE') || (entry.id && seenLogIds.has(entry.id))) continue;
      if (entry.id) seenLogIds.add(entry.id);
      issues.push(`${level}: ${entry.msg}`);
    }
  }
  return issues;
};

const drainTraceCounters = (instance: Cedarling): Record<string, number> => {
  const snapshot = instance.drainMetrics();
  const counters: Record<string, number> = {};
  try {
    const stats = snapshot.operational_stats;
    const entries: [string, unknown][] =
      stats instanceof Map ? Array.from(stats.entries()) : Object.entries(stats ?? {});
    for (const [key, value] of entries) {
      if (key.startsWith('trace.')) counters[key] = Number(value);
    }
  } finally {
    snapshot.free();
  }
  return counters;
};

export const collectTraceStatus = (
  instance: Cedarling,
  config: CedarlingConfig,
  requestId: string,
  trace?: TraceContext
): TraceStatus | null => {
  if (!isTraceEnabled(config)) return null;
  const status: TraceStatus = { executionId: trace?.execution_id, issues: [], counters: {}, hints: [] };
  if (isMemoryLog(config)) {
    try {
      status.recordStatus = traceRecordStatus(instance, requestId);
      status.issues = newTraceIssues(instance);
    } catch (err) {
      status.issues.push(`Could not read Cedarling logs: ${String(err)}`);
    }
  } else {
    status.hints.push('Set CEDARLING_LOG_TYPE to "memory" (with CEDARLING_LOG_TTL) to see TRACE record status and delivery errors.');
  }
  if (isMetricsEnabled(config)) {
    try {
      for (const [key, value] of Object.entries(drainTraceCounters(instance))) {
        traceCounters[key] = (traceCounters[key] ?? 0) + value;
      }
    } catch (err) {
      status.issues.push(`Could not read Cedarling metrics: ${String(err)}`);
    }
    status.counters = { ...traceCounters };
  } else {
    status.hints.push('Set CEDARLING_METRICS_COLLECTION to "enabled" to count TRACE records accepted and rejected by Lock Server.');
  }
  return status;
};

export const initTestInstance = async (config: CedarlingConfig, withDiagnostics: boolean): Promise<Cedarling> => {
  const testConfig: CedarlingConfig = withDiagnostics
    ? {
        ...config,
        CEDARLING_LOG_TYPE: 'memory',
        CEDARLING_LOG_TTL: config.CEDARLING_LOG_TTL ?? 120,
        CEDARLING_METRICS_COLLECTION: 'enabled',
      }
    : config;
  await ensureWasm();
  return init(testConfig);
};

export const checkTestDelivery = async (
  instance: Cedarling,
  request: Record<string, unknown>,
  trace: TraceContext
): Promise<string> => {
  let recordStatus: string | undefined;
  try {
    const result = await instance.authorizeUnsigned(JSON.stringify({ ...request, options: { trace } }));
    recordStatus = traceRecordStatus(instance, result.request_id);
  } finally {
    await instance.shutDown();
  }
  if (recordStatus !== 'emitted') {
    throw new Error(`Cedarling did not emit a TRACE record: ${recordStatus ?? 'no trace_record_status in the decision log'}`);
  }
  const issues = (['ERROR', 'WARN'] as const).flatMap((level) =>
    (instance.getLogsByTag(level) as LogEntry[]).filter((l) => l.msg?.includes('TRACE')).map((l) => `${level}: ${l.msg}`)
  );
  let counters: Record<string, number>;
  try {
    counters = drainTraceCounters(instance);
  } catch (err) {
    throw new Error(`Could not read Cedarling metrics to confirm delivery: ${String(err)} ${issues.join(' ')}`.trim());
  }
  const failed = (counters['trace.rejected'] ?? 0) + (counters['trace.dropped'] ?? 0) + (counters['trace.sign_failed'] ?? 0);
  if (failed > 0) {
    throw new Error(`Lock Server did not accept the test TRACE record. ${issues.join(' ')}`.trim());
  }
  if (counters['trace.accepted']) {
    return `Lock Server accepted the test record (trace_execution_id ${trace.execution_id})`;
  }
  if (issues.length > 0) {
    throw new Error(`TRACE delivery reported problems. ${issues.join(' ')}`);
  }
  return `Test record sent with no delivery errors reported (trace_execution_id ${trace.execution_id})`;
};
