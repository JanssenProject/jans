import React from 'react';
import { ChevronRight, Copy, RefreshCw, Trash2 } from 'lucide-react';
import {
  TraceEvidence,
  fetchTraceEvidence,
  isTraceEvidenceKey,
  listTraceEvidence,
  processDueTraceFetches,
  removeAllTraceEvidence,
  removeTraceEvidence,
} from '../services/traceEvidenceService';

const STATUS_STYLES: Record<TraceEvidence['fetch']['status'], string> = {
  scheduled: 'bg-gray-100 text-gray-600',
  fetching: 'bg-blue-50 text-blue-700',
  fetched: 'bg-emerald-50 text-emerald-700',
  'not-found': 'bg-amber-50 text-amber-700',
  error: 'bg-red-50 text-red-700',
};

const STATUS_LABELS: Record<TraceEvidence['fetch']['status'], string> = {
  scheduled: 'Fetch scheduled',
  fetching: 'Fetching',
  fetched: 'Fetched from Lock',
  'not-found': 'Not found in Lock',
  error: 'Fetch failed',
};

const recordCount = (entry: TraceEvidence): number => {
  const execution = entry.fetch.execution as { records?: unknown[]; total_records?: number } | undefined;
  if (typeof execution?.total_records === 'number') return execution.total_records;
  return Array.isArray(execution?.records) ? execution.records.length : 0;
};

const JsonBlock = ({ title, value }: { title: string; value: unknown }) => (
  <div>
    <div className="flex items-center justify-between">
      <h5 className="text-xs font-semibold text-[#002B49]">{title}</h5>
      <button
        onClick={() => navigator.clipboard.writeText(JSON.stringify(value, null, 2))}
        className="flex items-center gap-1 text-[11px] text-gray-500 hover:text-gray-700"
      >
        <Copy size={12} /> Copy
      </button>
    </div>
    <pre className="mt-1 max-h-72 overflow-auto rounded-lg bg-gray-50 border border-gray-200 p-3 text-[11px]">
      {JSON.stringify(value, null, 2)}
    </pre>
  </div>
);

const EvidenceRow = ({ entry, run }: { entry: TraceEvidence; run: (action: () => Promise<void>) => void }) => {
  const [expanded, setExpanded] = React.useState(false);
  const { fetch: fetchState } = entry;
  const sentEvidence = {
    request_type: entry.requestType,
    cedarling_request_id: entry.cedarlingRequestId,
    decision: entry.decision,
    trace_record_status: entry.recordStatus,
    producer_id: entry.producerId,
    kid: entry.kid,
    lock_server_configuration_uri: entry.lockConfigUri,
    trace: entry.trace,
    request: entry.request,
  };
  return (
    <li className="border border-gray-200 rounded-xl">
      <div className="flex items-center gap-3 px-4 py-3">
        <button
          onClick={() => setExpanded(!expanded)}
          aria-label={expanded ? 'Hide evidence details' : 'Show evidence details'}
          aria-expanded={expanded}
          className="text-gray-400 hover:text-gray-600"
        >
          <ChevronRight size={18} className={`transition-transform ${expanded ? 'rotate-90' : ''}`} />
        </button>
        <div className="flex-1 min-w-0 text-xs">
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-semibold text-gray-800">{new Date(entry.createdAt).toLocaleString()}</span>
            <span className="text-gray-500">{entry.requestType}</span>
            {entry.decision !== undefined && (
              <span className={entry.decision ? 'text-emerald-700 font-semibold' : 'text-red-600 font-semibold'}>
                {entry.decision ? 'ALLOW' : 'DENY'}
              </span>
            )}
            <span className={`rounded-full px-2 py-0.5 ${STATUS_STYLES[fetchState.status]}`}>
              {STATUS_LABELS[fetchState.status]}
              {fetchState.status === 'fetched' && ` · ${recordCount(entry)} record${recordCount(entry) === 1 ? '' : 's'}`}
            </span>
          </div>
          <div className="text-gray-500 truncate">
            trace_execution_id <code>{entry.trace.execution_id}</code>
            {fetchState.status === 'scheduled' && ` · after ${new Date(fetchState.fetchAfter).toLocaleTimeString()}`}
          </div>
          {fetchState.error && <div className="text-red-600 break-all">{fetchState.error}</div>}
        </div>
        <button
          onClick={() => run(() => fetchTraceEvidence(entry.id))}
          disabled={fetchState.status === 'fetching'}
          title="Fetch from Lock Server now"
          className="p-1.5 rounded-lg text-gray-500 hover:bg-gray-100 disabled:opacity-40"
        >
          <RefreshCw size={16} />
        </button>
        <button
          onClick={() => run(() => removeTraceEvidence([entry.id]))}
          title="Remove"
          className="p-1.5 rounded-lg text-red-500 hover:bg-red-50"
        >
          <Trash2 size={16} />
        </button>
      </div>
      {expanded && (
        <div className="border-t border-gray-100 px-4 py-3 space-y-3">
          <JsonBlock title="Evidence sent to Lock Server" value={sentEvidence} />
          {fetchState.execution !== undefined && (
            <JsonBlock title={`TRACE records from Lock Server (${fetchState.fetchedAt ?? ''})`} value={fetchState.execution} />
          )}
        </div>
      )}
    </li>
  );
};

export default function TraceEvidenceList() {
  const [entries, setEntries] = React.useState<TraceEvidence[]>([]);
  const [confirmClear, setConfirmClear] = React.useState(false);
  const [actionError, setActionError] = React.useState('');

  const run = React.useCallback((action: () => Promise<void>) => {
    setActionError('');
    action().catch((err: unknown) => setActionError(err instanceof Error ? err.message : String(err)));
  }, []);

  React.useEffect(() => {
    const refresh = () => run(async () => setEntries(await listTraceEvidence()));
    refresh();
    void processDueTraceFetches();
    const onChanged = (changes: Record<string, chrome.storage.StorageChange>, area: string) => {
      if (area === 'local' && Object.keys(changes).some(isTraceEvidenceKey)) refresh();
    };
    chrome.storage.onChanged.addListener(onChanged);
    return () => chrome.storage.onChanged.removeListener(onChanged);
  }, [run]);

  const clearAll = () =>
    run(async () => {
      await removeAllTraceEvidence();
      setConfirmClear(false);
    });

  return (
    <div className="space-y-4">
      <div className="flex flex-col gap-2 md:flex-row md:items-start md:justify-between">
        <div>
          <h2 className="text-xl font-bold text-gray-900">TRACE Evidence</h2>
          <p className="mt-1 text-sm text-gray-500">
            Evidence of each authorization request sent with a TRACE context. Tarp fetches the records of its
            execution from Lock Server 2 minutes after the request. Request tokens are not stored.
          </p>
        </div>
        {entries.length > 0 &&
          (confirmClear ? (
            <div className="flex items-center gap-2 text-sm">
              <span className="text-gray-600">Remove all {entries.length} entries?</span>
              <button onClick={clearAll} className="rounded-lg bg-red-600 px-3 py-1.5 text-white hover:bg-red-700">
                Remove all
              </button>
              <button
                onClick={() => setConfirmClear(false)}
                className="rounded-lg border border-gray-300 px-3 py-1.5 text-gray-600 hover:bg-gray-50"
              >
                Cancel
              </button>
            </div>
          ) : (
            <button
              onClick={() => setConfirmClear(true)}
              className="inline-flex items-center gap-2 rounded-lg border border-red-200 px-4 py-2 text-sm text-red-600 hover:bg-red-50"
            >
              <Trash2 size={16} /> Remove all
            </button>
          ))}
      </div>
      {actionError && (
        <p role="alert" className="text-red-500 text-sm font-medium bg-red-50 p-3 rounded-lg border border-red-100 break-all">
          {actionError}
        </p>
      )}
      {entries.length === 0 ? (
        <p className="text-sm text-gray-500">No TRACE evidence stored.</p>
      ) : (
        <ul className="space-y-2">
          {entries.map((entry) => (
            <EvidenceRow key={entry.id} entry={entry} run={run} />
          ))}
        </ul>
      )}
    </div>
  );
}
