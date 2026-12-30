import { localGet, localRemove, localSet } from '../../../shared/extensionStorage';
import { configIdOf, configSecretsKey, configSecretsOwner, isConfigSecretsKey } from './traceSetupService';
import {
  TraceEvidence,
  clearTraceFetchAlarms,
  isReadClientsKey,
  isTraceEvidenceKey,
  readClientsOwner,
  traceEvidenceKeyId,
  withEvidenceLock,
} from './traceEvidenceService';

export const removeOrphanedConfigData = (): Promise<void> => withEvidenceLock(removeOrphans);

export const deleteConfig = (id: string | undefined, rowIndex: number): Promise<void> =>
  withEvidenceLock(async () => {
    const { cedarlingConfig } = await localGet<Record<string, unknown>[]>(['cedarlingConfig']);
    if (!Array.isArray(cedarlingConfig)) return;
    const remaining = cedarlingConfig.filter((config, index) =>
      id ? config?.id !== id : index !== rowIndex || !!configIdOf(config)
    );
    await localSet({ cedarlingConfig: remaining });
    await removeOrphans();
  });

const removeOrphans = async (): Promise<void> => {
  const all = await localGet<unknown>(null);
  const configs = Array.isArray(all.cedarlingConfig) ? (all.cedarlingConfig as Record<string, unknown>[]) : [];
  const liveIds = new Set(configs.map(configIdOf).filter((id): id is string => !!id));
  const isOrphan = (owner: string | undefined) => (owner === undefined ? configs.length === 0 : !liveIds.has(owner));
  const legacySecretsReplaced = configs.every((config) => {
    const id = configIdOf(config);
    return id !== undefined && configSecretsKey(id) in all;
  });

  const keys: string[] = [];
  const evidenceIds: string[] = [];
  for (const [key, value] of Object.entries(all)) {
    if (isConfigSecretsKey(key)) {
      const owner = configSecretsOwner(key);
      if (owner === undefined ? legacySecretsReplaced : isOrphan(owner)) keys.push(key);
    } else if (isReadClientsKey(key)) {
      if (isOrphan(readClientsOwner(key))) keys.push(key);
    } else if (isTraceEvidenceKey(key)) {
      if (isOrphan((value as TraceEvidence | undefined)?.configId)) {
        keys.push(key);
        evidenceIds.push(traceEvidenceKeyId(key));
      }
    }
  }
  if (keys.length === 0) return;
  await localRemove(keys);
  await clearTraceFetchAlarms(evidenceIds);
};
