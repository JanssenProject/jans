export class StorageError extends Error {
  readonly quotaExceeded: boolean;

  constructor(operation: string, cause: string) {
    super(`Could not ${operation} extension storage: ${cause}`);
    this.name = 'StorageError';
    this.quotaExceeded = /quota/i.test(cause);
  }
}

const settle = <T>(operation: string, resolve: (value: T) => void, reject: (err: Error) => void, value: T) => {
  const error = chrome.runtime.lastError;
  if (error) reject(new StorageError(operation, error.message ?? 'unknown error'));
  else resolve(value);
};

export const localGet = <T = unknown>(keys: string | string[] | null): Promise<Record<string, T>> =>
  new Promise((resolve, reject) =>
    chrome.storage.local.get(keys, (result) =>
      settle('read from', resolve, reject, (result ?? {}) as Record<string, T>)
    )
  );

export const localSet = (items: Record<string, unknown>): Promise<void> =>
  new Promise((resolve, reject) => chrome.storage.local.set(items, () => settle('write to', resolve, reject, undefined)));

export const localRemove = (keys: string | string[]): Promise<void> =>
  new Promise((resolve, reject) =>
    chrome.storage.local.remove(keys, () => settle('remove from', resolve, reject, undefined))
  );
