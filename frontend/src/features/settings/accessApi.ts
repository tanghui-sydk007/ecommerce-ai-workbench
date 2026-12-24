export type AuthMethod = 'LOCAL' | 'OIDC'
export type WorkspaceKind = 'PRODUCT' | 'CASE'
export type FieldKind = 'SUMMARY' | 'ORIGINAL' | 'ATTACHMENT'
export type ActionKind = 'READ' | 'MODEL_INPUT' | 'EXPORT' | 'EDIT' | 'REVIEW' | 'READ_PUBLIC'

export interface FormalSession {
  sessionId: string
  accessToken: string
  merchantId: string
  subjectId: string
  displayName: string
  authMethod: AuthMethod
  expiresAt: string
}

export interface GrantEntry {
  storeId: string
  subjectId: string
  workspace: WorkspaceKind
  objectId: string
  field: FieldKind
  action: ActionKind
  createdAt: string
}

export interface AuditEntry {
  id: number
  storeId: string
  actorId: string
  targetSubjectId: string
  workspace: WorkspaceKind
  objectId: string
  field: FieldKind
  action: ActionKind
  mutation: 'GRANT' | 'REVOKE'
  reason: string
  createdAt: string
}

export interface GrantMutation {
  storeId: string
  targetSubjectId: string
  workspace: WorkspaceKind
  objectId: string
  field: FieldKind
  action: ActionKind
  reason: string
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

export function isUuid(value: string): boolean {
  return UUID_RE.test(value.trim())
}

export class ApiError extends Error {
  readonly status: number
  constructor(status: number, message: string) {
    super(message)
    this.status = status
  }
}

function errorMessage(status: number): string {
  if (status === 400) return '参数格式有误，请检查 UUID、字段与原因说明。'
  if (status === 401) return '认证失败或会话已失效，请重新登录。'
  if (status === 403) return '拒绝访问：无管理授权或后端未启用正式认证模式（默认 fail-closed 403）。'
  return `请求失败（HTTP ${status}）。`
}

async function requestJson<T>(url: string, init: RequestInit, token?: string): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (init.body !== undefined) headers['Content-Type'] = 'application/json'
  if (token) headers.Authorization = `Bearer ${token}`
  let response: Response
  try {
    response = await fetch(url, {
      ...init,
      headers,
      credentials: 'omit',
      cache: 'no-store',
      redirect: 'error',
      mode: 'same-origin',
    })
  } catch {
    throw new ApiError(0, '无法连接后端服务，请检查服务是否启动。')
  }
  if (!response.ok) {
    throw new ApiError(response.status, errorMessage(response.status))
  }
  return await response.json() as T
}

export function loginLocal(merchantId: string, username: string, password: string): Promise<FormalSession> {
  return requestJson<FormalSession>('/api/v1/auth/login', {
    method: 'POST',
    body: JSON.stringify({ merchantId: merchantId.trim(), username: username.trim(), password }),
  })
}

export function loginOidc(idToken: string): Promise<FormalSession> {
  return requestJson<FormalSession>('/api/v1/auth/oidc', {
    method: 'POST',
    body: JSON.stringify({ idToken: idToken.trim() }),
  })
}

export function logoutSession(token: string): Promise<{ revoked: boolean }> {
  return requestJson<{ revoked: boolean }>('/api/v1/auth/logout', { method: 'POST' }, token)
}

export function revokeAllSessions(token: string): Promise<{ tokenVersion: number }> {
  return requestJson<{ tokenVersion: number }>('/api/v1/auth/revoke-all', { method: 'POST' }, token)
}

export function listGrants(token: string, storeId: string, targetSubjectId: string): Promise<GrantEntry[]> {
  const q = new URLSearchParams({ storeId: storeId.trim(), targetSubjectId: targetSubjectId.trim() })
  return requestJson<GrantEntry[]>(`/api/v1/admin/access/grants?${q.toString()}`, { method: 'GET' }, token)
}

export function grantAccess(token: string, mutation: GrantMutation): Promise<{ changed: boolean }> {
  return requestJson<{ changed: boolean }>('/api/v1/admin/access/grants', {
    method: 'POST',
    body: JSON.stringify({
      ...mutation,
      storeId: mutation.storeId.trim(),
      targetSubjectId: mutation.targetSubjectId.trim(),
      objectId: mutation.objectId.trim(),
      reason: mutation.reason.trim(),
    }),
  }, token)
}

export function revokeAccess(token: string, mutation: GrantMutation): Promise<{ changed: boolean }> {
  return requestJson<{ changed: boolean }>('/api/v1/admin/access/grants', {
    method: 'DELETE',
    body: JSON.stringify({
      ...mutation,
      storeId: mutation.storeId.trim(),
      targetSubjectId: mutation.targetSubjectId.trim(),
      objectId: mutation.objectId.trim(),
      reason: mutation.reason.trim(),
    }),
  }, token)
}

export function listAudit(token: string, storeId: string, limit = 30): Promise<AuditEntry[]> {
  const q = new URLSearchParams({ storeId: storeId.trim(), limit: String(limit) })
  return requestJson<AuditEntry[]>(`/api/v1/admin/access/audit?${q.toString()}`, { method: 'GET' }, token)
}
