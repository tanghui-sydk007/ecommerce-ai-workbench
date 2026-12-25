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

const DEFAULT_TIMEOUT_MS = 15_000

export class ApiError extends Error {
  readonly status: number
  readonly aborted: boolean
  constructor(status: number, message: string, aborted = false) {
    super(message)
    this.status = status
    this.aborted = aborted
  }
}

export interface RequestOptions {
  signal?: AbortSignal
  timeoutMs?: number
}

function errorMessage(status: number): string {
  if (status === 400) return '参数格式有误，请检查 UUID、字段与原因说明。'
  if (status === 401) return '认证失败或会话已失效，请重新登录。'
  if (status === 403) return '拒绝访问：无管理授权或后端未启用正式认证模式（默认 fail-closed 403）。'
  if (status === 409) return '状态冲突或资源已存在，请刷新最新状态后重试。'
  return `请求失败（HTTP ${status}）。`
}

export async function requestJson<T>(
  url: string,
  init: RequestInit,
  token?: string,
  options?: RequestOptions,
): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (init.body !== undefined) headers['Content-Type'] = 'application/json'
  if (token) headers.Authorization = `Bearer ${token}`

  const controller = new AbortController()
  let timedOut = false
  const externalSignal = options?.signal
  const onExternalAbort = () => controller.abort()
  if (externalSignal) {
    if (externalSignal.aborted) {
      throw new ApiError(0, '请求已取消。', true)
    }
    externalSignal.addEventListener('abort', onExternalAbort, { once: true })
  }
  const timeoutMs = options?.timeoutMs ?? DEFAULT_TIMEOUT_MS
  const timer = setTimeout(() => {
    timedOut = true
    controller.abort()
  }, timeoutMs)

  try {
    let response: Response
    try {
      response = await fetch(url, {
        ...init,
        headers,
        signal: controller.signal,
        credentials: 'omit',
        cache: 'no-store',
        redirect: 'error',
        mode: 'same-origin',
      })
    } catch {
      if (externalSignal?.aborted) {
        throw new ApiError(0, '请求已取消。', true)
      }
      if (timedOut) {
        throw new ApiError(0, '请求超时，请检查后端服务状态。')
      }
      throw new ApiError(0, '无法连接后端服务，请检查服务是否启动。')
    }

    if (!response.ok) {
      throw new ApiError(response.status, errorMessage(response.status))
    }
    try {
      return await response.json() as T
    } catch {
      if (externalSignal?.aborted) {
        throw new ApiError(0, '请求已取消。', true)
      }
      if (timedOut) {
        throw new ApiError(0, '请求超时，请检查后端服务状态。')
      }
      throw new ApiError(response.status, '后端响应格式异常（非有效 JSON）。')
    }
  } finally {
    clearTimeout(timer)
    externalSignal?.removeEventListener('abort', onExternalAbort)
  }
}

export function loginLocal(
  merchantId: string,
  username: string,
  password: string,
  options?: RequestOptions,
): Promise<FormalSession> {
  return requestJson<FormalSession>('/api/v1/auth/login', {
    method: 'POST',
    body: JSON.stringify({ merchantId: merchantId.trim(), username: username.trim(), password }),
  }, undefined, options)
}

export function loginOidc(idToken: string, options?: RequestOptions): Promise<FormalSession> {
  return requestJson<FormalSession>('/api/v1/auth/oidc', {
    method: 'POST',
    body: JSON.stringify({ idToken: idToken.trim() }),
  }, undefined, options)
}

export function logoutSession(token: string, options?: RequestOptions): Promise<{ revoked: boolean }> {
  return requestJson<{ revoked: boolean }>('/api/v1/auth/logout', { method: 'POST' }, token, options)
}

export function revokeAllSessions(token: string, options?: RequestOptions): Promise<{ tokenVersion: number }> {
  return requestJson<{ tokenVersion: number }>('/api/v1/auth/revoke-all', { method: 'POST' }, token, options)
}

export function listGrants(
  token: string,
  storeId: string,
  targetSubjectId: string,
  options?: RequestOptions,
): Promise<GrantEntry[]> {
  const q = new URLSearchParams({ storeId: storeId.trim(), targetSubjectId: targetSubjectId.trim() })
  return requestJson<GrantEntry[]>(`/api/v1/admin/access/grants?${q.toString()}`, { method: 'GET' }, token, options)
}

export function grantAccess(
  token: string,
  mutation: GrantMutation,
  options?: RequestOptions,
): Promise<{ changed: boolean }> {
  return requestJson<{ changed: boolean }>('/api/v1/admin/access/grants', {
    method: 'POST',
    body: JSON.stringify({
      ...mutation,
      storeId: mutation.storeId.trim(),
      targetSubjectId: mutation.targetSubjectId.trim(),
      objectId: mutation.objectId.trim(),
      reason: mutation.reason.trim(),
    }),
  }, token, options)
}

export function revokeAccess(
  token: string,
  mutation: GrantMutation,
  options?: RequestOptions,
): Promise<{ changed: boolean }> {
  return requestJson<{ changed: boolean }>('/api/v1/admin/access/grants', {
    method: 'DELETE',
    body: JSON.stringify({
      ...mutation,
      storeId: mutation.storeId.trim(),
      targetSubjectId: mutation.targetSubjectId.trim(),
      objectId: mutation.objectId.trim(),
      reason: mutation.reason.trim(),
    }),
  }, token, options)
}

export function listAudit(
  token: string,
  storeId: string,
  limit = 30,
  options?: RequestOptions,
): Promise<AuditEntry[]> {
  const q = new URLSearchParams({ storeId: storeId.trim(), limit: String(limit) })
  return requestJson<AuditEntry[]>(`/api/v1/admin/access/audit?${q.toString()}`, { method: 'GET' }, token, options)
}
