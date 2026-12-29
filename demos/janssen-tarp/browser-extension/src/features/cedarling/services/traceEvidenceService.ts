import { v4 as uuidv4 } from 'uuid';
import { assertSecureUrl } from '../../../shared/urlSecurity';
import { requestClientCredentialsToken } from '../../../shared/clientCredentialsToken';
import { StorageError, localGet, localRemove, localSet } from '../../../shared/extensionStorage';

const EVIDENCE_PREFIX = 'traceEvidence:';
const ALARM_PREFIX = 'traceFetch:';
const LEGACY_READ_CLIENTS_STORAGE = 'cedarlingTraceReadClients';
const READ_CLIENTS_PREFIX = 'cedarlingTraceReadClients:';
export const TRACE_READ_SCOPE = 'https://jans.io/oauth/lock/trace.readonly';
const FETCH_DELAY_MINUTES = 2;
const MAX_ENTRIES = 5;
const FETCH_TIMEOUT_MS = 25_000;
const STALE_FETCH_MS = 60_000;
const KIB = 1024;
const EVIDENCE_BUDGET_BYTES = 5 * KIB * KIB;
const MAX_STORED_REQUEST_BYTES = 64 * KIB;
const MAX_STORED_EXECUTION_BYTES = 512 * KIB;
const EXECUTION_PAGE_SIZE = 1000;
const MAX_EXECUTION_PAGES = 100;

export type TraceReadClient = {
  clientId: string;
  clientSecret: string;
  tokenEndpoint: string;
  executionsEndpoint: string;
  lockConfigUri: string;
};

type FetchStatus = 'scheduled' | 'fetching' | 'fetched' | 'not-found' | 'error';

export type TraceEvidence = {
  id: string;
  createdAt: string;
  requestType: 'unsigned' | 'multi-issuer';
  request: Record<string, unknown>;
  decision?: boolean;
  cedarlingRequestId: string;
  recordStatus?: string;
  producerId?: string;
  kid?: string;
  lockConfigUri?: string;
  configId?: string;
  trace: {
    execution_id: string;
    execution_authority: string;
    workload_id: string;
    workload_instance_id?: string;
  };
  fetch: {
    status: FetchStatus;
    fetchAfter: string;
    startedAt?: string;
    claimId?: string;
    fetchedAt?: string;
    error?: string;
    execution?: unknown;
  };
};

type NewEvidence = Omit<TraceEvidence, 'id' | 'createdAt' | 'fetch'>;

type ReadClients = Record<string, TraceReadClient>;

const readClientsKey = (configId: string): string => READ_CLIENTS_PREFIX + configId;

export const isReadClientsKey = (key: string): boolean =>
  key === LEGACY_READ_CLIENTS_STORAGE || key.startsWith(READ_CLIENTS_PREFIX);

export const readClientsOwner = (key: string): string | undefined =>
  key.startsWith(READ_CLIENTS_PREFIX) ? key.slice(READ_CLIENTS_PREFIX.length) : undefined;

export const readClientItems = async (
  configId: string,
  lockConfigUri: string,
  client: TraceReadClient | null
): Promise<Record<string, unknown>> => {
  const key = readClientsKey(configId);
  const { [lockConfigUri]: _replaced, ...others } = (await localGet<ReadClients>([key]))[key] ?? {};
  return { [key]: client ? { ...others, [lockConfigUri]: client } : others };
};

export const loadTraceReadClient = async (
  lockConfigUri: string,
  configId?: string
): Promise<TraceReadClient | undefined> => {
  const all = await localGet<ReadClients>(null);
  const own = configId ? all[readClientsKey(configId)]?.[lockConfigUri] : undefined;
  if (own) return own;
  const match = Object.entries(all).find(([key, clients]) => isReadClientsKey(key) && clients?.[lockConfigUri]);
  return match?.[1][lockConfigUri];
};

const byteSize = (value: unknown): number => new TextEncoder().encode(JSON.stringify(value) ?? '').length;

const formatKib = (bytes: number): string => `${Math.ceil(bytes / KIB)} KiB`;

const limitForStorage = <T>(value: T, maxBytes: number, what: string): T | { omitted: string } => {
  const size = byteSize(value);
  return size <= maxBytes
    ? value
    : { omitted: `${what} is ${formatKib(size)}; Tarp stores at most ${formatKib(maxBytes)}, so it was not stored.` };
};

export const traceEvidenceKeyId = (key: string): string => key.slice(EVIDENCE_PREFIX.length);

export const clearTraceFetchAlarms = async (ids: string[]): Promise<void> => {
  if (!chrome.alarms?.clear) return;
  await Promise.all(ids.map((id) => new Promise<void>((resolve) => {
    chrome.alarms.clear(ALARM_PREFIX + id, () => {
      const error = chrome.runtime.lastError;
      if (error) console.error(`Could not clear the TRACE fetch alarm for ${id}: ${error.message}`);
      resolve();
    });
  })));
};

export const isTraceEvidenceKey = (key: string): boolean => key.startsWith(EVIDENCE_PREFIX);

export const listTraceEvidence = async (): Promise<TraceEvidence[]> => {
  const all = await localGet<TraceEvidence>(null);
  return Object.entries(all)
    .filter(([key]) => isTraceEvidenceKey(key))
    .map(([, value]) => value)
    .sort((a, b) => b.createdAt.localeCompare(a.createdAt));
};

const EVIDENCE_LOCK = 'janssen-tarp-trace-evidence';
let localEvidenceQueue: Promise<unknown> = Promise.resolve();

export const withEvidenceLock = <T>(task: () => Promise<T>): Promise<T> => {
  if (typeof navigator !== 'undefined' && navigator.locks?.request) {
    return navigator.locks.request(EVIDENCE_LOCK, task) as Promise<T>;
  }
  const result = localEvidenceQueue.then(task, task);
  localEvidenceQueue = result.catch(() => undefined);
  return result;
};

const getEvidence = async (id: string): Promise<TraceEvidence | undefined> =>
  (await localGet<TraceEvidence>([EVIDENCE_PREFIX + id]))[EVIDENCE_PREFIX + id];

const removeEvidenceKeys = async (ids: string[]): Promise<void> => {
  await localRemove(ids.map((id) => EVIDENCE_PREFIX + id));
  await clearTraceFetchAlarms(ids);
};

const putEvidence = async (entry: TraceEvidence): Promise<void> => {
  const needed = byteSize(entry);
  const others = (await listTraceEvidence()).filter((e) => e.id !== entry.id);
  let total = others.reduce((sum, e) => sum + byteSize(e), 0);
  const evict: string[] = [];
  for (let i = others.length - 1; i >= 0; i--) {
    if (others.length - evict.length < MAX_ENTRIES && total + needed <= EVIDENCE_BUDGET_BYTES) break;
    evict.push(others[i].id);
    total -= byteSize(others[i]);
  }
  if (evict.length > 0) await removeEvidenceKeys(evict);
  try {
    await localSet({ [EVIDENCE_PREFIX + entry.id]: entry });
  } catch (err) {
    if (err instanceof StorageError && err.quotaExceeded) {
      throw new Error(`Extension storage is full. Remove stored TRACE evidence or other data. (${err.message})`);
    }
    throw err;
  }
};

const updateFetch = (id: string, claimId: string, fetch: Partial<TraceEvidence['fetch']>): Promise<void> =>
  withEvidenceLock(async () => {
    const entry = await getEvidence(id);
    if (entry?.fetch.claimId !== claimId) return;
    await putEvidence({ ...entry, fetch: { ...entry.fetch, ...fetch, claimId: undefined } });
    await clearTraceFetchAlarms([id]);
  });

const errorMessage = (err: unknown): string => (err instanceof Error ? err.message : String(err));

const nextFetchTime = ({ fetch }: TraceEvidence): number | undefined => {
  if (fetch.status === 'scheduled') return Date.parse(fetch.fetchAfter);
  if (fetch.status === 'fetching') return Date.parse(fetch.startedAt ?? fetch.fetchAfter) + STALE_FETCH_MS;
};

const scheduleFetch = async (id: string, when: number) => {
  await chrome.alarms?.create(ALARM_PREFIX + id, { when });
  if (typeof window !== 'undefined') {
    window.setTimeout(() => void processDueTraceFetches(), when - Date.now() + 5_000);
  }
};

const redactRequestTokens = (request: Record<string, unknown>): Record<string, unknown> => {
  if (!Array.isArray(request.tokens)) return request;
  return {
    ...request,
    tokens: request.tokens.map((token) =>
      token && typeof token === 'object' ? { ...token, payload: '[REDACTED]' } : '[REDACTED]'
    ),
  };
};

// Same ownership rule as removeOrphans in configDataCleanup.ts.
const isConfigSaved = async (configId: string | undefined): Promise<boolean> => {
  const { cedarlingConfig } = await localGet<Record<string, unknown>[]>(['cedarlingConfig']);
  const configs = Array.isArray(cedarlingConfig) ? cedarlingConfig : [];
  return configId === undefined ? configs.length > 0 : configs.some((config) => config?.id === configId);
};

const recordTraceEvidence = async (evidence: NewEvidence): Promise<void> => {
  const now = Date.now();
  const entry: TraceEvidence = {
    ...evidence,
    request: limitForStorage(redactRequestTokens(evidence.request), MAX_STORED_REQUEST_BYTES, 'The request') as Record<
      string,
      unknown
    >,
    id: uuidv4(),
    createdAt: new Date(now).toISOString(),
    fetch: { status: 'scheduled', fetchAfter: new Date(now + FETCH_DELAY_MINUTES * 60_000).toISOString() },
  };
  await withEvidenceLock(async () => {
    if (!(await isConfigSaved(entry.configId))) return;
    await scheduleFetch(entry.id, Date.parse(entry.fetch.fetchAfter));
    await putEvidence(entry);
  });
};

export const removeTraceEvidence = (ids: string[]): Promise<void> => withEvidenceLock(() => removeEvidenceKeys(ids));

export const removeAllTraceEvidence = (): Promise<void> =>
  withEvidenceLock(async () => removeEvidenceKeys((await listTraceEvidence()).map((e) => e.id)));

export const getTraceReadToken = async (
  client: Pick<TraceReadClient, 'clientId' | 'clientSecret' | 'tokenEndpoint'>,
  signal?: AbortSignal
): Promise<string> =>
  (await requestClientCredentialsToken(client.tokenEndpoint, client.clientId, client.clientSecret, TRACE_READ_SCOPE, signal))
    .accessToken;

export const fetchTraceEvidence = async (id: string, dueOnly = false): Promise<void> => {
  const claim = await withEvidenceLock(async () => {
    const current = await getEvidence(id);
    if (!current) return;
    const now = Date.now();
    const when = nextFetchTime(current);
    if (dueOnly && (when === undefined || when > now)) return;
    if (current.fetch.status === 'fetching' && when !== undefined && when > now) return;
    const claimId = uuidv4();
    // Arm recovery before committing the claim, even if this context disappears mid-request.
    await scheduleFetch(id, now + STALE_FETCH_MS);
    await putEvidence({
      ...current,
      fetch: { ...current.fetch, status: 'fetching', startedAt: new Date(now).toISOString(), claimId, error: undefined },
    });
    return { entry: current, claimId };
  });
  if (!claim) return;
  const { entry, claimId } = claim;
  const controller = new AbortController();
  const deadline = setTimeout(() => controller.abort(new Error('TRACE fetch timed out')), FETCH_TIMEOUT_MS);
  try {
    if (!entry.lockConfigUri) {
      throw new Error('This entry does not record which Lock Server it was sent to, so Tarp does not fetch its records.');
    }
    const client = await loadTraceReadClient(entry.lockConfigUri, entry.configId);
    if (!client) {
      throw new Error(
        `No stored client for ${entry.lockConfigUri}, the Lock Server this evidence was sent to. Run TRACE setup for that Lock Server with the client ID and secret, and keep the client stored.`
      );
    }
    assertSecureUrl(client.executionsEndpoint, 'Lock TRACE executions endpoint');
    const token = await getTraceReadToken(client, controller.signal);
    const execution = await fetchExecutionRecords(client.executionsEndpoint, token, entry.trace, controller.signal);
    const fetchedAt = new Date().toISOString();
    if (!execution) {
      await updateFetch(id, claimId, { status: 'not-found', fetchedAt, execution: undefined });
      return;
    }
    const sameRecordId = execution.records.filter((r) => isRecord(r) && r.record_id === entry.cedarlingRequestId);
    const own = entry.producerId ? sameRecordId.filter((r) => isRecord(r) && r.producer_id === entry.producerId) : [];
    await updateFetch(id, claimId, {
      status: own.length > 0 ? 'fetched' : 'not-found',
      fetchedAt,
      error: own.length > 0 ? undefined : notFoundMessage(entry, execution.records.length, sameRecordId),
      execution: executionForStorage(execution, own),
    });
  } catch (err) {
    try {
      await updateFetch(id, claimId, { status: 'error', error: errorMessage(err) });
    } catch (storeErr) {
      console.error(`Could not store the TRACE fetch result of ${id}: ${errorMessage(storeErr)}`);
    }
  } finally {
    clearTimeout(deadline);
  }
};

type ExecutionRecords = { trace_execution_id: string; execution_authority?: string; records: unknown[] };

const isRecord = (value: unknown): value is Record<string, unknown> => !!value && typeof value === 'object';

const fetchExecutionRecords = async (
  executionsEndpoint: string,
  token: string,
  trace: TraceEvidence['trace'],
  signal: AbortSignal
): Promise<ExecutionRecords | undefined> => {
  const records: unknown[] = [];
  let executionAuthority: string | undefined;
  for (let page = 0; page < MAX_EXECUTION_PAGES; page++) {
    const url = new URL(`${executionsEndpoint.replace(/\/+$/, '')}/${encodeURIComponent(trace.execution_id)}`);
    url.searchParams.set('execution_authority', trace.execution_authority);
    url.searchParams.set('start', String(page * EXECUTION_PAGE_SIZE));
    url.searchParams.set('count', String(EXECUTION_PAGE_SIZE));
    const response = await fetch(url.toString(), { signal, headers: { Authorization: `Bearer ${token}` } });
    const body = await response.json().catch(() => undefined);
    signal.throwIfAborted();
    if (response.status === 404 && page === 0) return undefined;
    if (!response.ok) {
      throw new Error(`HTTP ${response.status} from ${url.origin}${url.pathname}: ${JSON.stringify(body)}`);
    }
    const pageRecords: unknown[] = Array.isArray(body?.records) ? body.records : [];
    executionAuthority ??= typeof body?.execution_authority === 'string' ? body.execution_authority : undefined;
    records.push(...pageRecords);
    if (pageRecords.length < EXECUTION_PAGE_SIZE) {
      return { trace_execution_id: trace.execution_id, execution_authority: executionAuthority, records };
    }
  }
  throw new Error(
    `The execution has more than ${MAX_EXECUTION_PAGES * EXECUTION_PAGE_SIZE} records; Tarp stopped reading it.`
  );
};

const notFoundMessage = (entry: TraceEvidence, total: number, sameRecordId: unknown[]): string => {
  const wanted = `record_id ${entry.cedarlingRequestId}, the request_id of this authorization`;
  if (!entry.producerId) {
    return `This entry does not record the producer ID of the authorization, so Tarp cannot match a record with ${wanted}.`;
  }
  if (sameRecordId.length === 0) {
    return `Lock Server has ${total} records for this execution, but none with ${wanted}.`;
  }
  const producers = [...new Set(sameRecordId.map((r) => String((r as Record<string, unknown>).producer_id)))].join(', ');
  return `Lock Server has a record with ${wanted}, but from producer ${producers}, not ${entry.producerId}.`;
};

const executionForStorage = (execution: ExecutionRecords, own: unknown[]): unknown => {
  const full = { ...execution, total_records: execution.records.length };
  if (byteSize(full) <= MAX_STORED_EXECUTION_BYTES) return full;
  return limitForStorage(
    {
      ...full,
      records: own,
      omitted: `The execution has ${execution.records.length} records (${formatKib(byteSize(execution))}), over the ${formatKib(MAX_STORED_EXECUTION_BYTES)} Tarp stores, so only the record of this authorization is stored.`,
    },
    MAX_STORED_EXECUTION_BYTES,
    'The record of this authorization'
  );
};

export const processDueTraceFetches = async (reconcile = false): Promise<void> => {
  let due: string[];
  try {
    due = await withEvidenceLock(async () => {
      const ids: string[] = [];
      for (const entry of await listTraceEvidence()) {
        const when = nextFetchTime(entry);
        if (when === undefined) continue;
        if (when <= Date.now()) ids.push(entry.id);
        else if (reconcile) await scheduleFetch(entry.id, when);
      }
      return ids;
    });
  } catch (err) {
    console.error(`Could not read stored TRACE evidence: ${errorMessage(err)}`);
    return;
  }
  for (const id of due) {
    try {
      await fetchTraceEvidence(id, true);
    } catch (err) {
      console.error(`Could not fetch TRACE records for ${id}: ${errorMessage(err)}`);
    }
  }
};

export const evidenceFailureMessage = (err: unknown): string =>
  `The authorization ran, but its TRACE evidence was not stored, and Tarp will not fetch its records from Lock Server: ${errorMessage(err)}`;

export const isTraceFetchAlarm = (name: string): boolean => name.startsWith(ALARM_PREFIX);

export const recordAuthorizationEvidence = async (params: {
  requestType: TraceEvidence['requestType'];
  config: Record<string, unknown>;
  request: Record<string, unknown>;
  cedarlingRequestId: string;
  decision: boolean;
  trace?: TraceEvidence['trace'];
  recordStatus?: string;
}): Promise<void> => {
  if (!params.trace) return;
  const str = (value: unknown) => (typeof value === 'string' && value ? value : undefined);
  await recordTraceEvidence({
    requestType: params.requestType,
    request: params.request,
    decision: params.decision,
    cedarlingRequestId: params.cedarlingRequestId,
    recordStatus: params.recordStatus,
    producerId: str(params.config.CEDARLING_TRACE_PRODUCER_ID) ?? str(params.config.CEDARLING_APPLICATION_NAME),
    kid: str(params.config.CEDARLING_TRACE_SIGNING_KID),
    lockConfigUri: str(params.config.CEDARLING_LOCK_SERVER_CONFIGURATION_URI)?.trim(),
    configId: str(params.config.id),
    trace: params.trace,
  });
};
