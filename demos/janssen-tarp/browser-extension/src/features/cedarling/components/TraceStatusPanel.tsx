import React from 'react';
import { TraceStatus } from '../services/cedarlingRuntime';

const COUNTER_LABELS: Record<string, string> = {
  'trace.emitted': 'Emitted',
  'trace.accepted': 'Accepted by Lock',
  'trace.rejected': 'Rejected by Lock',
  'trace.dropped': 'Dropped',
  'trace.sign_failed': 'Signing failed',
  'trace.chains_opened': 'Chains opened',
};

export default function TraceStatusPanel({ status }: { status: TraceStatus | null }) {
  if (!status) return null;
  const counters = Object.entries(status.counters);
  const healthy = !status.evidenceError && status.issues.length === 0 && (!status.recordStatus || status.recordStatus === 'emitted');
  return (
    <div
      className={`rounded-xl border p-4 text-xs space-y-2 ${healthy ? 'border-gray-200 bg-gray-50/50' : 'border-amber-200 bg-amber-50'}`}
    >
      <h4 className="text-sm font-bold text-[#002B49]">TRACE</h4>
      {status.executionId && (
        <p>
          <span className="font-semibold">trace_execution_id:</span> <code>{status.executionId}</code>
        </p>
      )}
      {status.recordStatus && (
        <p>
          <span className="font-semibold">Record status:</span> <code>{status.recordStatus}</code>
        </p>
      )}
      {counters.length > 0 && (
        <p>
          <span className="font-semibold">Since this page opened:</span>{' '}
          {counters.map(([key, value]) => `${COUNTER_LABELS[key] ?? key} ${value}`).join(' · ')}
        </p>
      )}
      {status.evidenceError && (
        <p role="alert" className="text-red-700 font-semibold break-all">
          {status.evidenceError}
        </p>
      )}
      {status.issues.length > 0 && (
        <ul className="list-disc pl-4 text-amber-800 space-y-1 break-all">
          {status.issues.map((issue) => (
            <li key={issue}>{issue}</li>
          ))}
        </ul>
      )}
      <p className="text-gray-500">Records are sent to Lock Server in the background. Delivery errors of earlier requests can appear here.</p>
      {status.hints.map((hint) => (
        <p key={hint} className="text-gray-500">
          {hint}
        </p>
      ))}
    </div>
  );
}
