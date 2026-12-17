import React from 'react';
import { AlertTriangle, ArrowLeft, Check, Circle, Loader2, MinusCircle, RefreshCw, X } from 'lucide-react';
import { v4 as uuidv4 } from 'uuid';
import { isSecureOrLoopbackUrl } from '../../../shared/urlSecurity';
import {
  TraceContextSettings,
  TRACE_ADMIN_SCOPE,
  TRACE_ENDPOINT_DISCOVERED,
  buildTraceContext,
  normalizeTraceEndpoint,
  currentSigningKeyX,
  defaultProducerId,
  defaultTraceContextSettings,
  describeHttpError,
  discoverLockEndpoints,
  findRecordedRegistration,
  forgetRegistration,
  getTraceAdminToken,
  hasSecretValue,
  lastRecordedKid,
  loadConfigSecrets,
  loadTraceContextSettings,
  registerProducerKey,
  rememberRegistration,
  resolveSigningKey,
} from '../services/traceSetupService';
import { checkTestDelivery, initTestInstance } from '../services/cedarlingRuntime';
import {
  TRACE_READ_SCOPE,
  TraceReadClient,
  getTraceReadToken,
  loadTraceReadClient,
  readClientItems,
} from '../services/traceEvidenceService';

interface TraceSetupProps {
  bootstrap: Record<string, unknown>;
  configId: string;
  onBack: () => void;
  onComplete: (
    bootstrap: Record<string, unknown>,
    settings: TraceContextSettings,
    getClientItems: () => Promise<Record<string, unknown>>
  ) => Promise<void>;
}

type StepStatus = 'pending' | 'running' | 'done' | 'skipped' | 'warning' | 'error';
type StepId = 'validate' | 'key' | 'discover' | 'token' | 'register' | 'readAccess' | 'init' | 'deliver' | 'save';
type Step = { id: StepId; label: string; status: StepStatus; detail?: string };

const INITIAL_STEPS: Step[] = [
  { id: 'validate', label: 'Validate TRACE properties', status: 'pending' },
  { id: 'key', label: 'Load or generate TRACE signing key', status: 'pending' },
  { id: 'discover', label: 'Discover Lock Server endpoints', status: 'pending' },
  { id: 'token', label: 'Get client_credentials access token with trace.admin scope', status: 'pending' },
  { id: 'register', label: 'Register or verify producer key in Lock Server', status: 'pending' },
  { id: 'readAccess', label: 'Check trace.readonly access for fetching TRACE records', status: 'pending' },
  { id: 'init', label: 'Test Cedarling initialization', status: 'pending' },
  { id: 'deliver', label: 'Send test TRACE record to Lock Server', status: 'pending' },
  { id: 'save', label: 'Save bootstrap configuration', status: 'pending' },
];

const PRODUCER_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._:/-]{0,254}$/;

const str = (value: unknown): string => (typeof value === 'string' ? value : '');

const StepIcon = ({ status }: { status: StepStatus }) => {
  switch (status) {
    case 'running':
      return <Loader2 size={16} className="animate-spin text-[#00B06E]" />;
    case 'done':
      return <Check size={16} className="text-[#00B06E]" />;
    case 'skipped':
      return <MinusCircle size={16} className="text-gray-400" />;
    case 'warning':
      return <AlertTriangle size={16} className="text-amber-500" />;
    case 'error':
      return <X size={16} className="text-red-500" />;
    default:
      return <Circle size={16} className="text-gray-300" />;
  }
};

const Field = ({
  label,
  value,
  onChange,
  type = 'text',
  placeholder,
  hint,
  rows,
}: {
  label: string;
  value: string;
  onChange: (value: string) => void;
  type?: string;
  placeholder?: string;
  hint?: string;
  rows?: number;
}) => (
  <label className="block">
    <span className="text-xs font-semibold text-[#002B49]">{label}</span>
    {rows ? (
      <textarea
        value={value}
        onChange={(e) => onChange(e.target.value)}
        placeholder={placeholder}
        rows={rows}
        className="mt-1 w-full px-3 py-2 border border-gray-300 rounded-lg text-xs font-mono focus:ring-2 focus:ring-[#00B06E] outline-none"
      />
    ) : (
      <input
        type={type}
        value={value}
        onChange={(e) => onChange(e.target.value)}
        placeholder={placeholder}
        autoComplete="off"
        className="mt-1 w-full px-3 py-2 border border-gray-300 rounded-lg text-xs focus:ring-2 focus:ring-[#00B06E] outline-none"
      />
    )}
    {hint && <span className="text-[11px] text-gray-500">{hint}</span>}
  </label>
);

const Checkbox = ({ label, checked, onChange }: { label: string; checked: boolean; onChange: (v: boolean) => void }) => (
  <label className="flex items-center gap-2 text-xs text-gray-700">
    <input type="checkbox" checked={checked} onChange={(e) => onChange(e.target.checked)} className="accent-[#00B06E]" />
    {label}
  </label>
);

const loadSavedUnsignedRequest = (): Promise<Record<string, unknown> | undefined> =>
  new Promise((resolve) =>
    chrome.storage.local.get(['authzRequest_unsigned'], (result) => resolve(result?.authzRequest_unsigned))
  );

export default function TraceSetup({ bootstrap, configId, onBack, onComplete }: TraceSetupProps) {
  const [lockConfigUri, setLockConfigUri] = React.useState(str(bootstrap.CEDARLING_LOCK_SERVER_CONFIGURATION_URI));
  const [ssaJwt, setSsaJwt] = React.useState(str(bootstrap.CEDARLING_LOCK_SSA_JWT));
  const [configuredPem, setConfiguredPem] = React.useState(str(bootstrap.CEDARLING_TRACE_SIGNING_KEY_PEM));
  const [producerId, setProducerId] = React.useState(str(bootstrap.CEDARLING_TRACE_PRODUCER_ID) || defaultProducerId());
  const [kid, setKid] = React.useState(str(bootstrap.CEDARLING_TRACE_SIGNING_KID));
  const [traceEndpoint, setTraceEndpoint] = React.useState(
    str(bootstrap.CEDARLING_TRACE_ENDPOINT) || TRACE_ENDPOINT_DISCOVERED
  );
  const [contextSettings, setContextSettings] = React.useState<TraceContextSettings>(defaultTraceContextSettings());
  const [clientId, setClientId] = React.useState('');
  const [clientSecret, setClientSecret] = React.useState('');
  const [recordedAt, setRecordedAt] = React.useState<string | undefined>();
  const [storeClient, setStoreClient] = React.useState(true);
  const [hasStoredClient, setHasStoredClient] = React.useState(false);
  const [sendTestRecord, setSendTestRecord] = React.useState(false);
  const [testRequest, setTestRequest] = React.useState('');
  const [steps, setSteps] = React.useState<Step[]>(INITIAL_STEPS);
  const [running, setRunning] = React.useState(false);
  const [errorMessage, setErrorMessage] = React.useState('');

  React.useEffect(() => {
    loadConfigSecrets(configId).then((secrets) => {
      if (!str(bootstrap.CEDARLING_LOCK_SSA_JWT) && secrets.CEDARLING_LOCK_SSA_JWT) setSsaJwt(secrets.CEDARLING_LOCK_SSA_JWT);
      if (!str(bootstrap.CEDARLING_TRACE_SIGNING_KEY_PEM) && secrets.CEDARLING_TRACE_SIGNING_KEY_PEM)
        setConfiguredPem(secrets.CEDARLING_TRACE_SIGNING_KEY_PEM);
    });
    loadTraceContextSettings().then((stored) => stored && setContextSettings(stored));
    if (!str(bootstrap.CEDARLING_TRACE_SIGNING_KID)) {
      lastRecordedKid().then((last) => setKid(last ?? `${defaultProducerId()}-${new Date().toISOString().slice(0, 10)}`));
    }
    loadSavedUnsignedRequest().then((saved) => {
      if (saved && str(saved.action)) {
        setTestRequest(JSON.stringify(saved, null, 2));
        setSendTestRecord(true);
      }
    });
  }, [bootstrap]);

  React.useEffect(() => {
    let cancelled = false;
    loadTraceReadClient(lockConfigUri.trim(), configId).then((client) => !cancelled && setHasStoredClient(!!client));
    return () => {
      cancelled = true;
    };
  }, [lockConfigUri]);

  React.useEffect(() => {
    let cancelled = false;
    currentSigningKeyX(configuredPem)
      .then((x) =>
        x
          ? findRecordedRegistration(x, {
              lockConfigUri: lockConfigUri.trim(),
              producerId: producerId.trim(),
              kid: kid.trim(),
            })
          : undefined
      )
      .then((recorded) => !cancelled && setRecordedAt(recorded?.verifiedAt));
    return () => {
      cancelled = true;
    };
  }, [configuredPem, lockConfigUri, producerId, kid]);

  const updateStep = (id: StepId, status: StepStatus, detail?: string) =>
    setSteps((prev) => prev.map((s) => (s.id === id ? { ...s, status, detail } : s)));

  const parseTestRequest = (): Record<string, unknown> => {
    try {
      const parsed = JSON.parse(testRequest);
      if (!parsed || typeof parsed !== 'object' || !str(parsed.action)) throw new Error('missing action');
      return parsed;
    } catch (err) {
      throw new Error(`Test request must be an unsigned authorization request in JSON with an action: ${String(err)}`);
    }
  };

  const validate = (): string | null => {
    if (!lockConfigUri.trim()) return 'CEDARLING_LOCK_SERVER_CONFIGURATION_URI is required.';
    if (!isSecureOrLoopbackUrl(lockConfigUri.trim()))
      return 'CEDARLING_LOCK_SERVER_CONFIGURATION_URI must use https:// (http:// is allowed only for localhost).';
    if (!ssaJwt.trim()) return 'CEDARLING_LOCK_SSA_JWT is required.';
    if (!PRODUCER_ID_PATTERN.test(producerId.trim()))
      return 'CEDARLING_TRACE_PRODUCER_ID must be 1 to 255 characters, start with a letter or digit, and use only letters, digits and . _ : / -';
    if (!kid.trim()) return 'CEDARLING_TRACE_SIGNING_KID is required.';
    if (kid.trim().length > 255) return 'CEDARLING_TRACE_SIGNING_KID must be at most 255 characters.';
    const endpoint = normalizeTraceEndpoint(traceEndpoint);
    if (endpoint !== TRACE_ENDPOINT_DISCOVERED && !isSecureOrLoopbackUrl(endpoint))
      return 'CEDARLING_TRACE_ENDPOINT must be "discovered" or an https:// URL (http:// is allowed only for localhost, 127.0.0.1 or [::1]).';
    if (!contextSettings.workload_id.trim()) return 'workload_id is required.';
    if (!contextSettings.execution_authority.trim()) return 'execution_authority is required.';
    if (contextSettings.pin_execution_id && !contextSettings.pinned_execution_id?.trim())
      return 'Enter the fixed trace_execution_id, or use a new one for every request.';
    if (!recordedAt && (!clientId.trim() || !clientSecret))
      return `Client ID and client secret of a client with the ${TRACE_ADMIN_SCOPE} scope are required to register the producer key.`;
    if ((clientId.trim() && !clientSecret) || (!clientId.trim() && clientSecret))
      return 'Enter both client ID and client secret, or neither.';
    return null;
  };

  const runSetup = async () => {
    setErrorMessage('');
    setSteps(INITIAL_STEPS);
    setRunning(true);
    let current: StepId = 'validate';
    try {
      updateStep('validate', 'running');
      const validationError = validate();
      if (validationError) throw new Error(validationError);
      const request = sendTestRecord ? parseTestRequest() : undefined;
      const registration = { lockConfigUri: lockConfigUri.trim(), producerId: producerId.trim(), kid: kid.trim() };
      const settings: TraceContextSettings = {
        execution_authority: contextSettings.execution_authority.trim(),
        workload_id: contextSettings.workload_id.trim(),
        workload_instance_id: contextSettings.workload_instance_id?.trim() || undefined,
        pin_execution_id: contextSettings.pin_execution_id,
        pinned_execution_id: contextSettings.pinned_execution_id?.trim() || undefined,
      };
      updateStep('validate', 'done');

      current = 'key';
      updateStep('key', 'running');
      const signingKey = await resolveSigningKey(configuredPem);
      const keySource = {
        configured: 'Using CEDARLING_TRACE_SIGNING_KEY_PEM from the configuration',
        storage: 'Reusing the key stored by this extension',
        generated: 'Generated a new Ed25519 key and stored it for reuse',
      }[signingKey.source];
      updateStep('key', 'done', keySource);

      const recorded = await findRecordedRegistration(signingKey.publicJwk.x, registration);
      const hasCredentials = !!clientId.trim() && !!clientSecret;
      let readClient: TraceReadClient | null | undefined;
      if (recorded && !hasCredentials) {
        const note = `Recorded as registered on ${recorded.verifiedAt}; not verified again because no credentials were given`;
        updateStep('discover', 'skipped', note);
        updateStep('token', 'skipped', note);
        updateStep('register', 'skipped', note);
        if (!storeClient) {
          readClient = null;
          updateStep('readAccess', 'skipped', 'Credentials are not stored, so TRACE records are not fetched');
        }
      } else {
        current = 'discover';
        updateStep('discover', 'running');
        const endpoints = await discoverLockEndpoints(registration.lockConfigUri);
        if (normalizeTraceEndpoint(traceEndpoint) !== TRACE_ENDPOINT_DISCOVERED) {
          updateStep('discover', 'done', `Records go to CEDARLING_TRACE_ENDPOINT ${normalizeTraceEndpoint(traceEndpoint)}`);
        } else if (endpoints.bulkEndpoint) {
          updateStep('discover', 'done', `Records go to the discovered endpoint ${endpoints.bulkEndpoint}`);
        } else {
          updateStep(
            'discover',
            'warning',
            'Lock Server publishes no trace_bulk_endpoint, so Cedarling will send no TRACE records. Set CEDARLING_TRACE_ENDPOINT.'
          );
        }

        current = 'token';
        updateStep('token', 'running');
        const adminToken = await getTraceAdminToken(endpoints.tokenEndpoint, clientId.trim(), clientSecret);
        const token = adminToken.accessToken;
        updateStep(
          'token',
          'done',
          [
            `grant_type=client_credentials at ${endpoints.tokenEndpoint}`,
            `scope: ${adminToken.scope ?? TRACE_ADMIN_SCOPE}`,
            adminToken.expiresIn !== undefined ? `expires in ${adminToken.expiresIn}s` : undefined,
          ]
            .filter(Boolean)
            .join(' · ')
        );

        current = 'register';
        updateStep('register', 'running');
        try {
          const result = await registerProducerKey(
            endpoints.producerKeysEndpoint,
            token,
            registration.producerId,
            registration.kid,
            signingKey.publicJwk
          );
          await rememberRegistration(signingKey, registration);
          updateStep(
            'register',
            'done',
            result === 'registered' ? 'Producer key registered' : 'Producer key is registered and valid'
          );
        } catch (err) {
          await forgetRegistration(signingKey, registration);
          setRecordedAt(undefined);
          throw err;
        }

        if (storeClient) {
          updateStep('readAccess', 'running');
          readClient = {
            clientId: clientId.trim(),
            clientSecret,
            tokenEndpoint: endpoints.tokenEndpoint,
            executionsEndpoint: endpoints.executionsEndpoint,
            lockConfigUri: registration.lockConfigUri,
          };
          try {
            await getTraceReadToken(readClient);
            updateStep('readAccess', 'done', endpoints.executionsEndpoint);
          } catch (err) {
            updateStep(
              'readAccess',
              'warning',
              `${describeHttpError(err)}. Grant ${TRACE_READ_SCOPE} to the client, or TRACE records cannot be fetched.`
            );
          }
        } else {
          readClient = null;
          updateStep('readAccess', 'skipped', 'Credentials are not stored, so TRACE records are not fetched');
        }
      }

      const finalBootstrap: Record<string, unknown> = {
        ...bootstrap,
        CEDARLING_LOCK: 'enabled',
        CEDARLING_LOCK_SERVER_CONFIGURATION_URI: registration.lockConfigUri,
        CEDARLING_LOCK_SSA_JWT: ssaJwt.trim(),
        CEDARLING_TRACE_PRODUCER_ID: registration.producerId,
        CEDARLING_TRACE_SIGNING_KID: registration.kid,
        CEDARLING_TRACE_ENDPOINT: normalizeTraceEndpoint(traceEndpoint),
        CEDARLING_TRACE_SIGNING_KEY_PEM: signingKey.privateKeyPem,
      };

      current = 'init';
      updateStep('init', 'running');
      const instance = await initTestInstance(finalBootstrap, false);
      await instance.shutDown();
      updateStep('init', 'done');

      current = 'deliver';
      if (request) {
        updateStep('deliver', 'running');
        const testInstance = await initTestInstance(finalBootstrap, true);
        updateStep('deliver', 'done', await checkTestDelivery(testInstance, request, buildTraceContext(settings)));
      } else {
        updateStep('deliver', 'skipped', 'Test record not requested');
      }

      current = 'save';
      updateStep('save', 'running');
      await onComplete(finalBootstrap, settings, async () => {
        // Resolve reuse under the save lock so a concurrent opt-out cannot be undone.
        if (recorded && !hasCredentials && storeClient) {
          readClient = await loadTraceReadClient(registration.lockConfigUri, configId);
          if (readClient) {
            updateStep('readAccess', 'skipped', 'Using the stored client');
          } else {
            updateStep('readAccess', 'warning', 'No stored client for this Lock Server: TRACE records will not be fetched. Enter the client ID and secret to enable it.');
          }
        }
        return readClient === undefined ? {} : readClientItems(configId, registration.lockConfigUri, readClient);
      });
      updateStep('save', 'done');
    } catch (err) {
      const msg = describeHttpError(err);
      updateStep(current, 'error', msg);
      setErrorMessage(msg);
    } finally {
      setRunning(false);
    }
  };

  const setContextField = (field: 'workload_id' | 'workload_instance_id' | 'execution_authority' | 'pinned_execution_id') =>
    (value: string) => setContextSettings((prev) => ({ ...prev, [field]: value }));

  return (
    <div className="space-y-4">
      <p className="text-sm text-gray-600">
        <code>CEDARLING_TRACE</code> is enabled. TRACE records are signed and sent to Lock Server, so
        <code> CEDARLING_LOCK</code> is set to <code>enabled</code>. Provide the values below.
      </p>

      <div className="space-y-4">
        <div className="grid grid-cols-1 gap-3">
          <Field
            label="CEDARLING_LOCK_SERVER_CONFIGURATION_URI"
            value={lockConfigUri}
            onChange={setLockConfigUri}
            placeholder="https://lock.example.org/.well-known/lock-server-configuration"
          />
          <Field
            label="CEDARLING_LOCK_SSA_JWT"
            value={ssaJwt}
            onChange={setSsaJwt}
            type="password"
            hint="Stored apart from the configuration and not shown in it."
          />
          <Field label="CEDARLING_TRACE_PRODUCER_ID" value={producerId} onChange={setProducerId} />
          <Field
            label="CEDARLING_TRACE_SIGNING_KID"
            value={kid}
            onChange={setKid}
            hint="Lock Server selects the producer key by this kid."
          />
          <Field
            label="CEDARLING_TRACE_ENDPOINT"
            value={traceEndpoint}
            onChange={setTraceEndpoint}
            placeholder={TRACE_ENDPOINT_DISCOVERED}
            hint='"discovered" (or empty) uses the trace_bulk_endpoint that Lock Server publishes. Otherwise give the URL of the TRACE bulk endpoint.'
          />
          {hasSecretValue(configuredPem) && (
            <p className="text-[11px] text-gray-500">
              Using the configured CEDARLING_TRACE_SIGNING_KEY_PEM. It is stored apart from the configuration.
            </p>
          )}
        </div>

        <div className="border-t border-gray-100 pt-3">
          <div className="flex items-center justify-between">
            <h3 className="text-sm font-bold text-[#002B49]">TRACE context for authorization requests</h3>
            <button
              type="button"
              onClick={() => setContextSettings(defaultTraceContextSettings())}
              className="flex items-center gap-1 text-xs text-gray-500 hover:text-gray-700"
            >
              <RefreshCw size={12} /> Reset to defaults
            </button>
          </div>
          <div className="grid grid-cols-2 gap-3 mt-2">
            <Field label="workload_id" value={contextSettings.workload_id} onChange={setContextField('workload_id')} />
            <Field
              label="workload_instance_id"
              value={contextSettings.workload_instance_id ?? ''}
              onChange={setContextField('workload_instance_id')}
            />
            <Field
              label="execution_authority"
              value={contextSettings.execution_authority}
              onChange={setContextField('execution_authority')}
            />
          </div>
          <div className="mt-3 space-y-2">
            <Checkbox
              label="Use a new trace_execution_id for every authorization request"
              checked={!contextSettings.pin_execution_id}
              onChange={(perRequest) =>
                setContextSettings((prev) => ({
                  ...prev,
                  pin_execution_id: !perRequest,
                  pinned_execution_id: prev.pinned_execution_id || uuidv4(),
                }))
              }
            />
            {contextSettings.pin_execution_id && (
              <Field
                label="Fixed trace_execution_id"
                value={contextSettings.pinned_execution_id ?? ''}
                onChange={setContextField('pinned_execution_id')}
                hint="Every authorization request is recorded in this one execution."
              />
            )}
          </div>
        </div>

        <div className="border-t border-gray-100 pt-3">
          <h3 className="text-sm font-bold text-[#002B49]">Producer key registration</h3>
          <p className="text-xs text-gray-500 mt-1">
            Client with the <code>{TRACE_ADMIN_SCOPE}</code> scope, used to register or verify the producer key. To fetch
            TRACE records after each authorization, the client also needs <code>{TRACE_READ_SCOPE}</code>.
            {recordedAt &&
              ` This key was recorded as registered on ${recordedAt}. Credentials are optional: give them to check the key in Lock Server again or to change the stored client.`}
            {hasStoredClient && ' A client is stored for this Lock Server.'}
          </p>
          <div className="grid grid-cols-2 gap-3 mt-2">
            <Field label="Client ID" value={clientId} onChange={setClientId} />
            <Field label="Client secret" value={clientSecret} onChange={setClientSecret} type="password" />
          </div>
          <div className="mt-2">
            <Checkbox
              label="Store the client ID and secret to fetch TRACE records from Lock Server"
              checked={storeClient}
              onChange={setStoreClient}
            />
            {storeClient && (
              <p className="mt-1 text-[11px] text-amber-700">
                Warning: the secret of a trace.admin client is stored unencrypted in the extension's local storage. Anyone
                with access to this browser profile can read it and manage producer keys in your evidence domain.
              </p>
            )}
          </div>
        </div>

        <div className="border-t border-gray-100 pt-3 space-y-2">
          <h3 className="text-sm font-bold text-[#002B49]">Delivery test</h3>
          <Checkbox
            label="Send one test authorization request and check that Lock Server accepts its TRACE record"
            checked={sendTestRecord}
            onChange={setSendTestRecord}
          />
          {sendTestRecord && (
            <Field
              label="Unsigned authorization request (principal, action, resource, context)"
              value={testRequest}
              onChange={setTestRequest}
              rows={6}
              hint="Must be valid for the policy store schema, or Cedarling emits no record."
            />
          )}
        </div>
      </div>

      <ul className="border border-gray-200 rounded-xl p-3 space-y-1.5 bg-gray-50/50">
        {steps.map((step) => (
          <li key={step.id} className="flex items-start gap-2 text-xs">
            <span className="mt-0.5">
              <StepIcon status={step.status} />
            </span>
            <span className="flex-1">
              <span className={step.status === 'error' ? 'text-red-600 font-semibold' : 'text-gray-700'}>{step.label}</span>
              {step.detail && <span className="block text-gray-500 break-all">{step.detail}</span>}
            </span>
          </li>
        ))}
      </ul>

      {errorMessage && (
        <p className="text-red-500 text-sm font-medium bg-red-50 p-3 rounded-lg border border-red-100 break-all">
          {errorMessage}
        </p>
      )}

      <div className="sticky bottom-0 -mx-8 px-8 py-3 bg-white border-t border-gray-100 flex gap-3">
        <button
          onClick={onBack}
          disabled={running}
          className="flex items-center gap-1 px-4 py-2.5 border border-gray-300 rounded-lg text-sm text-gray-600 hover:bg-gray-50 font-medium disabled:opacity-50"
        >
          <ArrowLeft size={16} /> Back
        </button>
        <button
          onClick={runSetup}
          disabled={running}
          className="px-5 py-2.5 bg-[#00B06E] hover:bg-[#00965e] text-white font-bold rounded-lg transition-all shadow-lg shadow-green-200 disabled:opacity-50"
        >
          {running ? 'Running…' : 'Set up TRACE and save'}
        </button>
      </div>
    </div>
  );
}
