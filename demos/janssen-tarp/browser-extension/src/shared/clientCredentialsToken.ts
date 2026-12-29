import { assertSecureUrl } from './urlSecurity';

export type ClientCredentialsToken = { accessToken: string; scope?: string; expiresIn?: number };

type TokenResponse = { status: number; body: Record<string, unknown> };

const formEncode = (value: string): string => encodeURIComponent(value);

// credentials: 'omit' keeps the browser from showing its own login dialog on a 401 Basic challenge.
const postToken = async (
  tokenEndpoint: string,
  headers: Record<string, string>,
  form: Record<string, string>,
  signal?: AbortSignal
): Promise<TokenResponse> => {
  const response = await fetch(tokenEndpoint, {
    method: 'POST',
    signal,
    credentials: 'omit',
    redirect: 'manual',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json', ...headers },
    body: new URLSearchParams(form).toString(),
  });
  if (response.type === 'opaqueredirect') {
    throw new Error('The token endpoint answered with a redirect. Token requests are not sent to redirect targets.');
  }
  const body = (await response.json().catch(() => ({}))) as Record<string, unknown>;
  signal?.throwIfAborted();
  return { status: response.status, body };
};

const describeFailure = ({ status, body }: TokenResponse): string => {
  const error = typeof body.error === 'string' ? body.error : undefined;
  const description = typeof body.error_description === 'string' ? body.error_description : undefined;
  return `HTTP ${status}${error ? ` ${error}` : ''}${description ? `: ${description}` : ''}`;
};

export const requestClientCredentialsToken = async (
  tokenEndpoint: string,
  clientId: string,
  clientSecret: string,
  scope: string,
  signal?: AbortSignal
): Promise<ClientCredentialsToken> => {
  assertSecureUrl(tokenEndpoint, 'token_endpoint');
  const form = { grant_type: 'client_credentials', scope };

  let result = await postToken(
    tokenEndpoint,
    { Authorization: `Basic ${btoa(`${formEncode(clientId)}:${formEncode(clientSecret)}`)}` },
    form,
    signal
  );
  if (result.status === 401) {
    const basicFailure = describeFailure(result);
    result = await postToken(tokenEndpoint, {}, { ...form, client_id: clientId, client_secret: clientSecret }, signal);
    if (result.status === 401) {
      throw new Error(
        `The token endpoint rejected the client with client_secret_basic (${basicFailure}) and client_secret_post (${describeFailure(result)}). Check the client ID, the secret and the client's token endpoint authentication method.`
      );
    }
  }

  const accessToken = result.body.access_token;
  if (result.status !== 200 || typeof accessToken !== 'string' || !accessToken) {
    throw new Error(`Token request for ${scope} failed: ${describeFailure(result)}`);
  }
  const granted = typeof result.body.scope === 'string' ? result.body.scope : undefined;
  if (granted && !granted.split(' ').includes(scope)) {
    throw new Error(`The client was not granted the ${scope} scope`);
  }
  return {
    accessToken,
    scope: granted,
    expiresIn: typeof result.body.expires_in === 'number' ? result.body.expires_in : undefined,
  };
};
