import { withEvidenceLock } from './traceEvidenceService';
import axios from 'axios';
import { v4 as uuidv4 } from 'uuid';
import { assertSecureUrl } from '../../../shared/urlSecurity';
import { ClientCredentialsToken, requestClientCredentialsToken } from '../../../shared/clientCredentialsToken';
import { localGet, localSet } from '../../../shared/extensionStorage';

export const TRACE_ADMIN_SCOPE = 'https://jans.io/oauth/lock/trace.admin';
const DEFAULT_EXECUTION_AUTHORITY = 'tarp-chatbot.example.org';
const SIGNING_KEY_STORAGE = 'cedarlingTraceSigningKey';
const TRACE_CONTEXT_STORAGE = 'cedarlingTraceContext';
const LEGACY_CONFIG_SECRETS_STORAGE = 'cedarlingConfigSecrets';
const CONFIG_SECRETS_PREFIX = 'cedarlingConfigSecrets:';
const REGISTRATIONS_STORAGE = 'cedarlingTraceKeyRegistrations';
const AUTHORIZED_EVENT_KINDS = ['AUTHORIZATION_DECISION'];
export const SECRET_PROPERTIES = ['CEDARLING_TRACE_SIGNING_KEY_PEM', 'CEDARLING_LOCK_SSA_JWT'] as const;

export type TraceContext = {
  execution_id: string;
  execution_authority: string;
  workload_id: string;
  workload_instance_id?: string;
};

export type TraceContextSettings = Omit<TraceContext, 'execution_id'> & {
  pin_execution_id: boolean;
  pinned_execution_id?: string;
};

type ConfigSecrets = Partial<Record<(typeof SECRET_PROPERTIES)[number], string>>;

type PublicJwk = { kty: 'OKP'; crv: 'Ed25519'; x: string };

type KeyRegistration = { lockConfigUri: string; producerId: string; kid: string };

type StoredSigningKey = {
  privateKeyPem: string;
  publicJwk: PublicJwk;
  createdAt: string;
};

type SigningKey = { privateKeyPem: string; publicJwk: PublicJwk; source: 'configured' | 'storage' | 'generated' };

type ProducerKey = {
  producer_id: string;
  kid: string;
  public_key_jwk?: Record<string, string>;
  revoked_at?: string | null;
  valid_from?: string | null;
  valid_until?: string | null;
  authorized_event_kinds?: string[];
};

export const isTraceEnabled = (bootstrap: Record<string, unknown> | null | undefined): boolean =>
  String(bootstrap?.CEDARLING_TRACE ?? '').toLowerCase() === 'enabled';

export const PRODUCER_ID_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._:/-]{0,254}$/;

export const defaultProducerId = (): string =>
  `janssen-tarp-${chrome.runtime.id.replace(/[^A-Za-z0-9._:/-]/g, '-')}`.slice(0, 255);

export const defaultTraceContextSettings = (): TraceContextSettings => ({
  execution_authority: DEFAULT_EXECUTION_AUTHORITY,
  workload_id: chrome.runtime.getURL(''),
  workload_instance_id: chrome.runtime.id,
  pin_execution_id: false,
});

export const buildTraceContext = (settings: TraceContextSettings): TraceContext => ({
  execution_id: settings.pin_execution_id && settings.pinned_execution_id ? settings.pinned_execution_id : uuidv4(),
  execution_authority: settings.execution_authority,
  workload_id: settings.workload_id,
  ...(settings.workload_instance_id ? { workload_instance_id: settings.workload_instance_id } : {}),
});

const storageGet = async <T>(key: string): Promise<T | undefined> => (await localGet<T>([key]))[key];

const storageSet = (key: string, value: unknown): Promise<void> => localSet({ [key]: value });

export const loadTraceContextSettings = async (): Promise<TraceContextSettings | undefined> => {
  const stored = await storageGet<TraceContextSettings & { execution_id?: string }>(TRACE_CONTEXT_STORAGE);
  if (!stored) return undefined;
  if (stored.pin_execution_id === undefined) {
    const { execution_id: legacy, ...rest } = stored;
    return { ...rest, pin_execution_id: false, pinned_execution_id: legacy };
  }
  return stored;
};

export const traceContextSettingsItems = (settings: TraceContextSettings): Record<string, unknown> => ({
  [TRACE_CONTEXT_STORAGE]: settings,
});

export const configIdOf = (config: Record<string, unknown> | undefined): string | undefined =>
  typeof config?.id === 'string' && config.id ? config.id : undefined;

export const isConfigSecretsKey = (key: string): boolean =>
  key === LEGACY_CONFIG_SECRETS_STORAGE || key.startsWith(CONFIG_SECRETS_PREFIX);

export const configSecretsOwner = (key: string): string | undefined =>
  key.startsWith(CONFIG_SECRETS_PREFIX) ? key.slice(CONFIG_SECRETS_PREFIX.length) : undefined;

export const configSecretsKey = (configId: string): string => CONFIG_SECRETS_PREFIX + configId;

export const loadConfigSecrets = async (configId?: string): Promise<ConfigSecrets> => {
  const keys = configId ? [configSecretsKey(configId), LEGACY_CONFIG_SECRETS_STORAGE] : [LEGACY_CONFIG_SECRETS_STORAGE];
  const stored = await localGet<ConfigSecrets>(keys);
  return (configId ? stored[configSecretsKey(configId)] : undefined) ?? stored[LEGACY_CONFIG_SECRETS_STORAGE] ?? {};
};

export const hasSecretValue = (value: unknown): value is string => typeof value === 'string' && value.trim() !== '';

const splitSecrets = (config: Record<string, unknown>): { publicConfig: Record<string, unknown>; secrets: ConfigSecrets } => {
  const publicConfig = { ...config };
  const secrets: ConfigSecrets = {};
  for (const property of SECRET_PROPERTIES) {
    const value = publicConfig[property];
    delete publicConfig[property];
    if (hasSecretValue(value)) secrets[property] = value;
  }
  return { publicConfig, secrets };
};

export const redactSecrets = (config: Record<string, unknown>): Record<string, unknown> => {
  const redacted = { ...config };
  for (const property of SECRET_PROPERTIES) {
    if (hasSecretValue(redacted[property])) redacted[property] = '[REDACTED]';
  }
  return redacted;
};

export const saveConfigWithSecrets = async (
  config: Record<string, unknown> & { id: string },
  related: Record<string, unknown> | (() => Promise<Record<string, unknown>>) = {},
  signal?: AbortSignal
): Promise<Record<string, unknown>> =>
  withEvidenceLock(async () => {
    const { publicConfig, secrets } = splitSecrets(config);
    const relatedItems = typeof related === 'function' ? await related() : related;
    signal?.throwIfAborted();
    await localSet({ ...relatedItems, [configSecretsKey(config.id)]: secrets, cedarlingConfig: [publicConfig] });
    return publicConfig;
  });

export const withStoredSecrets = async (config: Record<string, unknown>): Promise<Record<string, unknown>> => {
  const secrets = await loadConfigSecrets(configIdOf(config));
  const merged = { ...config };
  for (const property of SECRET_PROPERTIES) {
    if (!hasSecretValue(merged[property]) && hasSecretValue(secrets[property])) merged[property] = secrets[property];
  }
  return merged;
};

const loadStoredSigningKey = (): Promise<StoredSigningKey | undefined> =>
  storageGet<StoredSigningKey>(SIGNING_KEY_STORAGE);

const toBase64 = (bytes: ArrayBuffer): string => {
  let binary = '';
  new Uint8Array(bytes).forEach((b) => (binary += String.fromCharCode(b)));
  return btoa(binary);
};

const pkcs8ToPem = (pkcs8: ArrayBuffer): string => {
  const lines = toBase64(pkcs8).match(/.{1,64}/g) ?? [];
  return `-----BEGIN PRIVATE KEY-----\n${lines.join('\n')}\n-----END PRIVATE KEY-----\n`;
};

const pemToPkcs8 = (pem: string): ArrayBuffer => {
  const body = pem
    .replace(/-----BEGIN PRIVATE KEY-----/, '')
    .replace(/-----END PRIVATE KEY-----/, '')
    .replace(/\s+/g, '');
  const binary = atob(body);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes.buffer;
};

const publicJwkFromPem = async (pem: string): Promise<PublicJwk> => {
  const key = await crypto.subtle.importKey('pkcs8', pemToPkcs8(pem), { name: 'Ed25519' }, true, ['sign']);
  const jwk = await crypto.subtle.exportKey('jwk', key);
  if (jwk.kty !== 'OKP' || jwk.crv !== 'Ed25519' || !jwk.x) {
    throw new Error('CEDARLING_TRACE_SIGNING_KEY_PEM is not an Ed25519 private key');
  }
  return { kty: 'OKP', crv: 'Ed25519', x: jwk.x };
};

const generateSigningKey = async (): Promise<{ privateKeyPem: string; publicJwk: PublicJwk }> => {
  const pair = (await crypto.subtle.generateKey({ name: 'Ed25519' }, true, ['sign', 'verify'])) as CryptoKeyPair;
  const pkcs8 = await crypto.subtle.exportKey('pkcs8', pair.privateKey);
  const jwk = await crypto.subtle.exportKey('jwk', pair.publicKey);
  return { privateKeyPem: pkcs8ToPem(pkcs8), publicJwk: { kty: 'OKP', crv: 'Ed25519', x: jwk.x as string } };
};

export const resolveSigningKey = async (configuredPem: unknown): Promise<SigningKey> => {
  const stored = await loadStoredSigningKey();
  if (hasSecretValue(configuredPem)) {
    const publicJwk = await publicJwkFromPem(configuredPem);
    const source = stored?.publicJwk?.x === publicJwk.x ? 'storage' : 'configured';
    return { privateKeyPem: configuredPem, publicJwk, source };
  }
  if (stored?.privateKeyPem && stored.publicJwk?.x) {
    return { privateKeyPem: stored.privateKeyPem, publicJwk: stored.publicJwk, source: 'storage' };
  }
  const generated = await generateSigningKey();
  await storageSet(SIGNING_KEY_STORAGE, {
    ...generated,
    createdAt: new Date().toISOString(),
  } satisfies StoredSigningKey);
  return { ...generated, source: 'generated' };
};

const sameRegistration = (a: KeyRegistration, b: KeyRegistration) =>
  a.lockConfigUri === b.lockConfigUri && a.producerId === b.producerId && a.kid === b.kid;

type RecordedRegistration = KeyRegistration & { x: string; verifiedAt: string };

const loadRegistrations = async (): Promise<RecordedRegistration[]> =>
  (await storageGet<RecordedRegistration[]>(REGISTRATIONS_STORAGE)) ?? [];

export const findRecordedRegistration = async (
  x: string,
  registration: KeyRegistration
): Promise<RecordedRegistration | undefined> =>
  (await loadRegistrations()).find((r) => r.x === x && sameRegistration(r, registration));

export const currentSigningKeyX = async (configuredPem: unknown): Promise<string | undefined> => {
  if (hasSecretValue(configuredPem)) {
    try {
      return (await publicJwkFromPem(configuredPem)).x;
    } catch {
      return undefined;
    }
  }
  return (await loadStoredSigningKey())?.publicJwk?.x;
};

export const rememberRegistration = async (key: SigningKey, registration: KeyRegistration): Promise<void> => {
  const others = (await loadRegistrations()).filter((r) => !(r.x === key.publicJwk.x && sameRegistration(r, registration)));
  await storageSet(REGISTRATIONS_STORAGE, [
    ...others,
    { ...registration, x: key.publicJwk.x, verifiedAt: new Date().toISOString() },
  ]);
};

export const forgetRegistration = async (key: SigningKey, registration: KeyRegistration): Promise<void> => {
  const remaining = (await loadRegistrations()).filter((r) => !(r.x === key.publicJwk.x && sameRegistration(r, registration)));
  await storageSet(REGISTRATIONS_STORAGE, remaining);
};

export const lastRecordedKid = async (): Promise<string | undefined> => {
  const registrations = await loadRegistrations();
  return registrations[registrations.length - 1]?.kid;
};

export type LockEndpoints = {
  tokenEndpoint: string;
  producerKeysEndpoint: string;
  executionsEndpoint: string;
  bulkEndpoint?: string;
};

export const TRACE_ENDPOINT_DISCOVERED = 'discovered';

export const normalizeTraceEndpoint = (value: string): string => {
  const trimmed = value.trim();
  return !trimmed || trimmed.toLowerCase() === TRACE_ENDPOINT_DISCOVERED ? TRACE_ENDPOINT_DISCOVERED : trimmed;
};

const issuerToOidcUrl = (issuer: string): string => {
  const base = /^https?:\/\//i.test(issuer) ? issuer : `https://${issuer}`;
  return `${base.replace(/\/+$/, '')}/.well-known/openid-configuration`;
};

export const discoverLockEndpoints = async (lockConfigUri: string): Promise<LockEndpoints> => {
  assertSecureUrl(lockConfigUri, 'CEDARLING_LOCK_SERVER_CONFIGURATION_URI');
  const { data: lockConfig } = await axios.get(lockConfigUri);
  if (!lockConfig?.issuer) {
    throw new Error('Lock Server configuration has no issuer');
  }

  let traceEndpoint: string | undefined;
  let executionsEndpoint: string | undefined;
  let bulkEndpoint: string | undefined;
  try {
    const govopsUri = new URL('govops-trace-configuration', lockConfigUri).toString();
    const { data: govops } = await axios.get(govopsUri);
    traceEndpoint = govops?.audit?.trace_endpoint;
    executionsEndpoint = govops?.audit?.trace_execution_endpoint;
    bulkEndpoint = govops?.audit?.trace_bulk_endpoint;
  } catch {
    traceEndpoint = undefined;
  }
  if (!traceEndpoint) {
    const logEndpoint: string | undefined = lockConfig?.audit?.log_endpoint;
    if (!logEndpoint || !logEndpoint.endsWith('/audit/log')) {
      throw new Error('Lock Server publishes no TRACE endpoint. Check that TRACE is enabled in Lock Server.');
    }
    traceEndpoint = logEndpoint.replace(/\/audit\/log$/, '/audit/trace');
  }
  const producerKeysEndpoint = `${traceEndpoint.replace(/\/+$/, '')}/admin/producer-keys`;
  assertSecureUrl(producerKeysEndpoint, 'Lock TRACE admin endpoint');
  executionsEndpoint ||= `${traceEndpoint.replace(/\/+$/, '')}/executions`;
  assertSecureUrl(executionsEndpoint, 'Lock TRACE executions endpoint');

  const oidcUrl = issuerToOidcUrl(lockConfig.issuer);
  assertSecureUrl(oidcUrl, 'OpenID configuration URL');
  const { data: oidc } = await axios.get(oidcUrl);
  if (!oidc?.token_endpoint) {
    throw new Error('OpenID configuration of the Lock Server issuer has no token_endpoint');
  }
  assertSecureUrl(oidc.token_endpoint, 'token_endpoint');
  bulkEndpoint ||= lockConfig?.audit?.trace_bulk_endpoint;
  return { tokenEndpoint: oidc.token_endpoint, producerKeysEndpoint, executionsEndpoint, bulkEndpoint };
};

export const getTraceAdminToken = (
  tokenEndpoint: string,
  clientId: string,
  clientSecret: string
): Promise<ClientCredentialsToken> => requestClientCredentialsToken(tokenEndpoint, clientId, clientSecret, TRACE_ADMIN_SCOPE);

export type RegisterResult = 'registered' | 'already-registered';

const KEY_VALID_FROM_SKEW_MS = 5 * 60 * 1000;

export const registerProducerKey = async (
  producerKeysEndpoint: string,
  token: string,
  producerId: string,
  kid: string,
  publicJwk: PublicJwk
): Promise<RegisterResult> => {
  const headers = { Authorization: `Bearer ${token}` };
  const { data } = await axios.get(producerKeysEndpoint, { headers, params: { producer_id: producerId } });
  const existing = (data?.keys as ProducerKey[] | undefined)?.find(
    (k) => k.producer_id === producerId && k.kid === kid
  );
  if (existing) {
    if (existing.public_key_jwk?.x !== publicJwk.x) {
      throw new Error(`Lock Server already has kid "${kid}" for producer "${producerId}" with a different public key. Use a new CEDARLING_TRACE_SIGNING_KID.`);
    }
    const now = new Date();
    if (existing.revoked_at && new Date(existing.revoked_at) <= now) {
      throw new Error(`Key "${kid}" of producer "${producerId}" is revoked. Use a new CEDARLING_TRACE_SIGNING_KID.`);
    }
    if (existing.valid_from && new Date(existing.valid_from) > now) {
      throw new Error(`Key "${kid}" of producer "${producerId}" is not valid until ${existing.valid_from}, so Lock Server rejects its records until then. Use a new CEDARLING_TRACE_SIGNING_KID.`);
    }
    if (existing.valid_until && new Date(existing.valid_until) <= now) {
      throw new Error(`Key "${kid}" of producer "${producerId}" expired at ${existing.valid_until}. Use a new CEDARLING_TRACE_SIGNING_KID.`);
    }
    if (!existing.authorized_event_kinds?.includes('AUTHORIZATION_DECISION')) {
      throw new Error(`Key "${kid}" of producer "${producerId}" is not authorized for AUTHORIZATION_DECISION records. Use a new CEDARLING_TRACE_SIGNING_KID.`);
    }
    return 'already-registered';
  }
  await axios.post(
    producerKeysEndpoint,
    {
      producer_id: producerId,
      kid,
      public_key_jwk: publicJwk,
      authorized_event_kinds: AUTHORIZED_EVENT_KINDS,
      valid_from: new Date(Date.now() - KEY_VALID_FROM_SKEW_MS).toISOString(),
      valid_until: null,
    },
    { headers: { ...headers, 'Content-Type': 'application/json' } }
  );
  return 'registered';
};

export const describeHttpError = (err: unknown): string => {
  if (axios.isAxiosError(err)) {
    const body = err.response?.data;
    const detail = body ? (typeof body === 'string' ? body : JSON.stringify(body)) : err.message;
    return err.response ? `HTTP ${err.response.status} from ${err.config?.url}: ${detail}` : `${err.message} (${err.config?.url})`;
  }
  return err instanceof Error ? err.message : String(err);
};

export const withTraceOptions = async <T extends Record<string, unknown>>(
  config: Record<string, unknown> | undefined,
  request: T
): Promise<{ request: T & { options?: { trace: TraceContext } }; trace?: TraceContext }> => {
  if (!isTraceEnabled(config)) return { request };
  const settings = await loadTraceContextSettings();
  if (!settings) return { request };
  const trace = buildTraceContext(settings);
  return { request: { ...request, options: { trace } }, trace };
};
