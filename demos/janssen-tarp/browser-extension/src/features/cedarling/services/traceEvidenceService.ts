import { v4 as uuidv4 } from 'uuid';
import { assertSecureUrl } from '../../../shared/urlSecurity';
import { requestClientCredentialsToken } from '../../../shared/clientCredentialsToken';

const EVIDENCE_PREFIX = 'traceEvidence:';
const ALARM_PREFIX = 'traceFetch:';
const READ_CLIENT_STORAGE = 'cedarlingTraceReadClient';
export const TRACE_READ_SCOPE = 'https://jans.io/oauth/lock/trace.readonly';
const FETCH_DELAY_MINUTES = 2;
const MAX_ENTRIES = 100;
const STALE_FETCH_MS = 60_000;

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
    fetchedAt?: string;
    error?: string;
    execution?: unknown;
  };
};

type NewEvidence = Omit<TraceEvidence, 'id' | 'createdAt' | 'fetch'>;

const storageGet = <T>(keys: string[] | null): Promise<Record<string, T>> =>
  new Promise((resolve) => chrome.storage.local.get(keys, (result) => resolve((result ?? {}) as Record<string, T>)));

const storageSet = (items: Record<string, unknown>): Promise<void> =>
  new Promise((resolve) => chrome.storage.local.set(items, () => resolve()));

const storageRemove = (keys: string | string[]): Promise<void> =>
  new Promise((resolve) => chrome.storage.local.remove(keys, () => resolve()));

export const saveTraceReadClient = (client: TraceReadClient): Promise<void> => storageSet({ [READ_CLIENT_STORAGE]: client });

export const loadTraceReadClient = async (): Promise<TraceReadClient | undefined> =>
  (await storageGet<TraceReadClient>([READ_CLIENT_STORAGE]))[READ_CLIENT_STORAGE];

export const clearTraceReadClient = (): Promise<void> => storageRemove(READ_CLIENT_STORAGE);

export const isTraceEvidenceKey = (key: string): boolean => key.startsWith(EVIDENCE_PREFIX);

export const listTraceEvidence = async (): Promise<TraceEvidence[]> => {
  const all = await storageGet<TraceEvidence>(null);
  return Object.entries(all)
    .filter(([key]) => isTraceEvidenceKey(key))
    .map(([, value]) => value)
    .sort((a, b) => b.createdAt.localeCompare(a.createdAt));
};

const getEvidence = async (id: string): Promise<TraceEvidence | undefined> =>
  (await storageGet<TraceEvidence>([EVIDENCE_PREFIX + id]))[EVIDENCE_PREFIX + id];

const putEvidence = (entry: TraceEvidence): Promise<void> => storageSet({ [EVIDENCE_PREFIX + entry.id]: entry });

const updateFetch = async (id: string, fetch: Partial<TraceEvidence['fetch']>): Promise<void> => {
  const entry = await getEvidence(id);
  if (!entry) return;
  await putEvidence({ ...entry, fetch: { ...entry.fetch, ...fetch } });
};

const scheduleFetch = (id: string, delayMinutes: number) => {
  if (chrome.alarms?.create) {
    chrome.alarms.create(ALARM_PREFIX + id, { delayInMinutes: delayMinutes });
  }
  if (typeof window !== 'undefined') {
    window.setTimeout(() => void processDueTraceFetches(), delayMinutes * 60_000 + 5_000);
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

const recordTraceEvidence = async (evidence: NewEvidence): Promise<void> => {
  const now = Date.now();
  const entry: TraceEvidence = {
    ...evidence,
    request: redactRequestTokens(evidence.request),
    id: uuidv4(),
    createdAt: new Date(now).toISOString(),
    fetch: { status: 'scheduled', fetchAfter: new Date(now + FETCH_DELAY_MINUTES * 60_000).toISOString() },
  };
  await putEvidence(entry);
  const existing = await listTraceEvidence();
  if (existing.length > MAX_ENTRIES) {
    await removeTraceEvidence(existing.slice(MAX_ENTRIES).map((e) => e.id));
  }
  scheduleFetch(entry.id, FETCH_DELAY_MINUTES);
};

export const removeTraceEvidence = async (ids: string[]): Promise<void> => {
  await storageRemove(ids.map((id) => EVIDENCE_PREFIX + id));
  if (chrome.alarms?.clear) ids.forEach((id) => chrome.alarms.clear(ALARM_PREFIX + id));
};

export const removeAllTraceEvidence = async (): Promise<void> =>
  removeTraceEvidence((await listTraceEvidence()).map((e) => e.id));

export const getTraceReadToken = async (
  client: Pick<TraceReadClient, 'clientId' | 'clientSecret' | 'tokenEndpoint'>
): Promise<string> =>
  (await requestClientCredentialsToken(client.tokenEndpoint, client.clientId, client.clientSecret, TRACE_READ_SCOPE))
    .accessToken;

export const fetchTraceEvidence = async (id: string): Promise<void> => {
  const entry = await getEvidence(id);
  if (!entry) return;
  await updateFetch(id, { status: 'fetching', startedAt: new Date().toISOString(), error: undefined });
  try {
    const client = await loadTraceReadClient();
    if (!client) {
      throw new Error('No stored client to fetch TRACE records. Run TRACE setup again with the client ID and secret.');
    }
    assertSecureUrl(client.executionsEndpoint, 'Lock TRACE executions endpoint');
    const token = await getTraceReadToken(client);
    const url = new URL(`${client.executionsEndpoint.replace(/\/+$/, '')}/${encodeURIComponent(entry.trace.execution_id)}`);
    url.searchParams.set('execution_authority', entry.trace.execution_authority);
    url.searchParams.set('start', '0');
    url.searchParams.set('count', '100');
    const response = await fetch(url.toString(), { headers: { Authorization: `Bearer ${token}` } });
    const body = await response.json().catch(() => undefined);
    if (response.status === 404) {
      await updateFetch(id, { status: 'not-found', fetchedAt: new Date().toISOString(), execution: body });
      return;
    }
    if (!response.ok) {
      throw new Error(`HTTP ${response.status} from ${url.origin}${url.pathname}: ${JSON.stringify(body)}`);
    }
    const records = Array.isArray(body?.records) ? body.records : [];
    await updateFetch(id, {
      status: records.length > 0 ? 'fetched' : 'not-found',
      fetchedAt: new Date().toISOString(),
      execution: body,
    });
  } catch (err) {
    await updateFetch(id, { status: 'error', error: err instanceof Error ? err.message : String(err) });
  }
};

export const processDueTraceFetches = async (): Promise<void> => {
  const now = Date.now();
  const due = (await listTraceEvidence()).filter(
    (e) =>
      (e.fetch.status === 'scheduled' && Date.parse(e.fetch.fetchAfter) <= now) ||
      (e.fetch.status === 'fetching' && now - Date.parse(e.fetch.startedAt ?? e.fetch.fetchAfter) > STALE_FETCH_MS)
  );
  for (const entry of due) {
    await fetchTraceEvidence(entry.id);
  }
};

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
    trace: params.trace,
  });
};
