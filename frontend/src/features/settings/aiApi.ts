import {
  requestJson,
  type FieldKind,
  type RequestOptions,
  type WorkspaceKind,
} from './accessApi'

export type PurposeKind = 'SPEC_REVIEW' | 'CUSTOMER_REPLY'
export type ModelTierKind = 'FAST' | 'STANDARD' | 'REASONING'
export type ProviderModeKind = 'FIXED_OFFLINE' | 'OPENAI_COMPATIBLE'
export type LifecycleStatusKind = 'DRAFT' | 'TRIALED' | 'ACTIVE' | 'RETIRED'
export type ExecutionStatusKind = 'IN_FLIGHT' | 'SUCCEEDED' | 'FALLBACK_MANUAL' | 'RATE_LIMITED' | 'BUDGET_EXCEEDED' | 'DENIED'

export interface CapabilityEntry {
  storeId: string
  code: string
  version: string
  workspace: WorkspaceKind
  purpose: PurposeKind
  allowedFields: FieldKind[]
  tier: ModelTierKind
  providerMode: ProviderModeKind
  maxUnits: number
  status: LifecycleStatusKind
  createdBy: string
  trialedBy: string | null
  activatedBy: string | null
  trialObjectId: string | null
  trialEvidenceRevision: number | null
  createdAt: string
  updatedAt: string
}

export interface ExecutionResultEntry {
  auditId: string
  operationMode: 'TRIAL' | 'EXECUTE'
  capabilityCode: string
  capabilityVersion: string
  evidenceRevision: number
  tier: ModelTierKind
  resolvedProvider: string
  prunedFields: string[]
  inputDigest: string
  status: ExecutionStatusKind
  outputText: string | null
  fallbackReason: string | null
  unitsCharged: number
  createdAt: string
}

export interface RegisterCapabilityPayload {
  storeId: string
  workspace: WorkspaceKind
  objectId: string
  code: string
  version: string
  purpose: PurposeKind
  allowedFields: FieldKind[]
  tier: ModelTierKind
  providerMode: ProviderModeKind
  maxUnits: number
}

export interface ExecuteCapabilityPayload {
  storeId: string
  workspace: WorkspaceKind
  objectId: string
  requestId: string
  evidenceRevision: number
  sections: Partial<Record<FieldKind, Record<string, unknown>>>
}

const CODE_RE = /^[a-z][a-z0-9._-]{1,63}$/
const VERSION_RE = /^v[1-9][0-9]{0,8}$/

export function isCapabilityCode(value: string): boolean {
  return CODE_RE.test(value.trim())
}

export function isCapabilityVersion(value: string): boolean {
  return VERSION_RE.test(value.trim())
}

export function listCapabilities(
  token: string,
  storeId: string,
  workspace: WorkspaceKind,
  objectId: string,
  options?: RequestOptions,
): Promise<CapabilityEntry[]> {
  const q = new URLSearchParams({
    storeId: storeId.trim(),
    workspace,
    objectId: objectId.trim(),
  })
  return requestJson<CapabilityEntry[]>(`/api/v1/ai/capabilities?${q.toString()}`, { method: 'GET' }, token, options)
}

export function registerCapability(
  token: string,
  payload: RegisterCapabilityPayload,
  options?: RequestOptions,
): Promise<CapabilityEntry> {
  return requestJson<CapabilityEntry>('/api/v1/ai/capabilities', {
    method: 'POST',
    body: JSON.stringify({
      ...payload,
      storeId: payload.storeId.trim(),
      objectId: payload.objectId.trim(),
      code: payload.code.trim(),
      version: payload.version.trim(),
    }),
  }, token, options)
}

export function trialCapability(
  token: string,
  code: string,
  version: string,
  payload: ExecuteCapabilityPayload,
  options?: RequestOptions,
): Promise<ExecutionResultEntry> {
  const c = encodeURIComponent(code.trim())
  const v = encodeURIComponent(version.trim())
  return requestJson<ExecutionResultEntry>(`/api/v1/ai/capabilities/${c}/${v}/trial`, {
    method: 'POST',
    body: JSON.stringify({
      ...payload,
      storeId: payload.storeId.trim(),
      objectId: payload.objectId.trim(),
      requestId: payload.requestId.trim(),
    }),
  }, token, options)
}

export function activateCapability(
  token: string,
  code: string,
  version: string,
  scope: { storeId: string, workspace: WorkspaceKind, objectId: string },
  options?: RequestOptions,
): Promise<CapabilityEntry> {
  const c = encodeURIComponent(code.trim())
  const v = encodeURIComponent(version.trim())
  return requestJson<CapabilityEntry>(`/api/v1/ai/capabilities/${c}/${v}/activate`, {
    method: 'POST',
    body: JSON.stringify({
      storeId: scope.storeId.trim(),
      workspace: scope.workspace,
      objectId: scope.objectId.trim(),
    }),
  }, token, options)
}

export function retireCapability(
  token: string,
  code: string,
  version: string,
  scope: { storeId: string, workspace: WorkspaceKind, objectId: string },
  options?: RequestOptions,
): Promise<CapabilityEntry> {
  const c = encodeURIComponent(code.trim())
  const v = encodeURIComponent(version.trim())
  return requestJson<CapabilityEntry>(`/api/v1/ai/capabilities/${c}/${v}/retire`, {
    method: 'POST',
    body: JSON.stringify({
      storeId: scope.storeId.trim(),
      workspace: scope.workspace,
      objectId: scope.objectId.trim(),
    }),
  }, token, options)
}

export function executeCapability(
  token: string,
  code: string,
  version: string,
  payload: ExecuteCapabilityPayload,
  options?: RequestOptions,
): Promise<ExecutionResultEntry> {
  const c = encodeURIComponent(code.trim())
  const v = encodeURIComponent(version.trim())
  return requestJson<ExecutionResultEntry>(`/api/v1/ai/capabilities/${c}/${v}/execute`, {
    method: 'POST',
    body: JSON.stringify({
      ...payload,
      storeId: payload.storeId.trim(),
      objectId: payload.objectId.trim(),
      requestId: payload.requestId.trim(),
    }),
  }, token, options)
}

export function listAiAudit(
  token: string,
  storeId: string,
  workspace: WorkspaceKind,
  objectId: string,
  options?: RequestOptions,
): Promise<ExecutionResultEntry[]> {
  const q = new URLSearchParams({
    storeId: storeId.trim(),
    workspace,
    objectId: objectId.trim(),
  })
  return requestJson<ExecutionResultEntry[]>(`/api/v1/ai/audit?${q.toString()}`, { method: 'GET' }, token, options)
}
