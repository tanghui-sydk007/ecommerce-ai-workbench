import {
  requestJson,
  type RequestOptions,
  type WorkspaceKind,
} from './accessApi'

export type AdapterKind = 'FILE_IMPORT' | 'ODOO_SANDBOX' | 'STOREFRONT_SANDBOX' | 'HELPDESK_SANDBOX'
export type ConnectionStatus = 'ACTIVE' | 'PAUSED' | 'REVOKED'
export type IngestStatus = 'ACCEPTED' | 'DEDUPLICATED' | 'CONFLICTED' | 'REJECTED'
export type ActionStatus = 'RESERVED' | 'SUCCEEDED' | 'UNKNOWN' | 'FAILED'

export interface ConnectionEntry {
  storeId: string
  connectionId: string
  sourceSystem: string
  adapterKind: AdapterKind
  status: ConnectionStatus
  createdBy: string
  createdAt: string
  updatedAt: string
}

export interface ValidationErrorEntry {
  code: string
  field: string
  message: string
}

export interface IngestResultEntry {
  status: IngestStatus
  envelopeId: string | null
  conflictId: string | null
  contentDigest: string | null
  errors: ValidationErrorEntry[]
}

export interface BatchIngestReportEntry {
  accepted: number
  deduplicated: number
  conflicted: number
  rejected: number
  results: IngestResultEntry[]
}

export interface StoredEnvelopeEntry {
  id: string
  connectionId: string
  recordType: string
  sourceSystem: string
  sourceEventId: string
  sourceRevision: string
  dataClass: string
  locator: string
  observedAt: string
  receivedAt: string
  ingestedAt: string
  contentDigest: string
  payloadJson: string
}

export interface ConflictEntry {
  id: string
  connectionId: string
  recordType: string
  sourceSystem: string
  sourceEventId: string
  sourceRevision: string
  existingDigest: string
  incomingDigest: string
  existingEnvelopeId: string
  detectedAt: string
}

export interface ActionRecordEntry {
  storeId: string
  workspace: WorkspaceKind
  objectId: string
  actionKey: string
  actionKind: string
  requestDigest: string
  status: ActionStatus
  actorId: string
  receiptRef: string | null
  errorDetail: string | null
  createdAt: string
  updatedAt: string
}

export interface ConnectorScope {
  storeId: string
  workspace: WorkspaceKind
  objectId: string
}

export interface RegisterConnectionPayload extends ConnectorScope {
  connectionId: string
  sourceSystem: string
  adapterKind: AdapterKind
}

const CONNECTION_ID_RE = /^[a-zA-Z0-9._-]{3,64}$/
const SOURCE_SYSTEM_RE = /^[a-z][a-z0-9._-]{1,63}$/

export function isConnectionId(value: string): boolean {
  return CONNECTION_ID_RE.test(value.trim())
}

export function isSourceSystem(value: string): boolean {
  return SOURCE_SYSTEM_RE.test(value.trim())
}

export function listConnections(
  token: string,
  scope: ConnectorScope,
  options?: RequestOptions,
): Promise<ConnectionEntry[]> {
  const q = new URLSearchParams({
    storeId: scope.storeId.trim(),
    workspace: scope.workspace,
    objectId: scope.objectId.trim(),
  })
  return requestJson<ConnectionEntry[]>(`/api/v1/connectors/connections?${q.toString()}`, { method: 'GET' }, token, options)
}

export function registerConnection(
  token: string,
  payload: RegisterConnectionPayload,
  options?: RequestOptions,
): Promise<ConnectionEntry> {
  return requestJson<ConnectionEntry>('/api/v1/connectors/connections', {
    method: 'POST',
    body: JSON.stringify({
      storeId: payload.storeId.trim(),
      workspace: payload.workspace,
      objectId: payload.objectId.trim(),
      connectionId: payload.connectionId.trim(),
      sourceSystem: payload.sourceSystem.trim(),
      adapterKind: payload.adapterKind,
    }),
  }, token, options)
}

export function updateConnectionStatus(
  token: string,
  connectionId: string,
  scope: ConnectorScope,
  status: ConnectionStatus,
  options?: RequestOptions,
): Promise<ConnectionEntry> {
  const c = encodeURIComponent(connectionId.trim())
  return requestJson<ConnectionEntry>(`/api/v1/connectors/connections/${c}/status`, {
    method: 'PATCH',
    body: JSON.stringify({
      storeId: scope.storeId.trim(),
      workspace: scope.workspace,
      objectId: scope.objectId.trim(),
      status,
    }),
  }, token, options)
}

export function ingestEnvelopes(
  token: string,
  scope: ConnectorScope,
  envelopes: Record<string, unknown>[],
  options?: RequestOptions,
): Promise<BatchIngestReportEntry> {
  return requestJson<BatchIngestReportEntry>('/api/v1/connectors/ingest', {
    method: 'POST',
    body: JSON.stringify({
      storeId: scope.storeId.trim(),
      workspace: scope.workspace,
      objectId: scope.objectId.trim(),
      envelopes,
    }),
  }, token, options)
}

export function listEnvelopes(
  token: string,
  scope: ConnectorScope,
  connectionId: string,
  options?: RequestOptions,
): Promise<StoredEnvelopeEntry[]> {
  const q = new URLSearchParams({
    storeId: scope.storeId.trim(),
    workspace: scope.workspace,
    objectId: scope.objectId.trim(),
    connectionId: connectionId.trim(),
  })
  return requestJson<StoredEnvelopeEntry[]>(`/api/v1/connectors/envelopes?${q.toString()}`, { method: 'GET' }, token, options)
}

export function listConflicts(
  token: string,
  scope: ConnectorScope,
  connectionId: string,
  options?: RequestOptions,
): Promise<ConflictEntry[]> {
  const q = new URLSearchParams({
    storeId: scope.storeId.trim(),
    workspace: scope.workspace,
    objectId: scope.objectId.trim(),
    connectionId: connectionId.trim(),
  })
  return requestJson<ConflictEntry[]>(`/api/v1/connectors/conflicts?${q.toString()}`, { method: 'GET' }, token, options)
}

export function reserveAction(
  token: string,
  scope: ConnectorScope,
  actionKey: string,
  actionKind: string,
  actionParams: Record<string, unknown>,
  options?: RequestOptions,
): Promise<ActionRecordEntry> {
  return requestJson<ActionRecordEntry>('/api/v1/connectors/actions/reserve', {
    method: 'POST',
    body: JSON.stringify({
      storeId: scope.storeId.trim(),
      workspace: scope.workspace,
      objectId: scope.objectId.trim(),
      actionKey: actionKey.trim(),
      actionKind: actionKind.trim(),
      actionParams,
    }),
  }, token, options)
}

export function getAction(
  token: string,
  actionKey: string,
  scope: ConnectorScope,
  options?: RequestOptions,
): Promise<ActionRecordEntry> {
  const k = encodeURIComponent(actionKey.trim())
  const q = new URLSearchParams({
    storeId: scope.storeId.trim(),
    workspace: scope.workspace,
    objectId: scope.objectId.trim(),
  })
  return requestJson<ActionRecordEntry>(`/api/v1/connectors/actions/${k}?${q.toString()}`, { method: 'GET' }, token, options)
}

export function settleAction(
  token: string,
  actionKey: string,
  scope: ConnectorScope,
  expectedRequestDigest: string,
  receiptRef: string,
  options?: RequestOptions,
): Promise<ActionRecordEntry> {
  const k = encodeURIComponent(actionKey.trim())
  return requestJson<ActionRecordEntry>(`/api/v1/connectors/actions/${k}/settle`, {
    method: 'POST',
    body: JSON.stringify({
      storeId: scope.storeId.trim(),
      workspace: scope.workspace,
      objectId: scope.objectId.trim(),
      expectedRequestDigest: expectedRequestDigest.trim(),
      receiptRef: receiptRef.trim(),
    }),
  }, token, options)
}

export function markActionUnknown(
  token: string,
  actionKey: string,
  scope: ConnectorScope,
  detail: string,
  options?: RequestOptions,
): Promise<ActionRecordEntry> {
  const k = encodeURIComponent(actionKey.trim())
  return requestJson<ActionRecordEntry>(`/api/v1/connectors/actions/${k}/unknown`, {
    method: 'POST',
    body: JSON.stringify({
      storeId: scope.storeId.trim(),
      workspace: scope.workspace,
      objectId: scope.objectId.trim(),
      detail: detail.trim(),
    }),
  }, token, options)
}

export function reconcileAction(
  token: string,
  actionKey: string,
  scope: ConnectorScope,
  expectedRequestDigest: string,
  upstreamSucceeded: boolean,
  receiptRef: string | null,
  detail: string,
  options?: RequestOptions,
): Promise<ActionRecordEntry> {
  const k = encodeURIComponent(actionKey.trim())
  return requestJson<ActionRecordEntry>(`/api/v1/connectors/actions/${k}/reconcile`, {
    method: 'POST',
    body: JSON.stringify({
      storeId: scope.storeId.trim(),
      workspace: scope.workspace,
      objectId: scope.objectId.trim(),
      expectedRequestDigest: expectedRequestDigest.trim(),
      upstreamSucceeded,
      receiptRef: receiptRef?.trim() || null,
      detail: detail.trim(),
    }),
  }, token, options)
}
