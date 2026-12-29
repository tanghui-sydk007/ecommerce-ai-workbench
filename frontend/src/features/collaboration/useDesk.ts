import { onMounted, onUnmounted, ref, shallowRef } from 'vue'
import type { Task } from '../desk/model'

type Operator = 'op' | 'cs'
type Reason = 'HANDOFF' | 'CORRECTION' | 'ABSENCE' | 'REASSIGNED'
type Mode = 'NORMAL' | 'DISABLED' | 'TIMEOUT'

interface Assignment {
  revision: number
  actor: Operator
  owner: Operator | null
  operation: 'INITIALIZE' | 'CLAIM' | 'RELEASE' | 'TRANSFER'
  reason: Reason | 'SPEC_REVIEW' | 'MISSING_PROOF'
  at: string
}

interface Run {
  id: string
  evidenceRevision: number
  draftVersion: number
  template: string
  status: 'READY' | 'DISABLED' | 'PAUSED' | 'NO_BUDGET' | 'UNKNOWN' | 'LATE' | 'STALE'
  candidate: string | null
  evidence: string | null
  unresolved: string | null
  nextStep: string | null
  calls: number
  cost: number | null
  createdAt: string
}

export interface Ticket extends Task {
  owner: Operator | null
  revision: number
  evidenceRevision: number
  canClaim: boolean
  canReadMaterials: boolean
  editableShops?: string[]
  recipient: Operator | null
  history: Assignment[]
  generation: {
    version: number
    draft: string
    adoptedRunId: string | null
    runs: Run[]
  }
}

export interface Desk<ImageTarget = unknown> {
  merchant: string
  actor: Operator
  tasks: Ticket[]
  hasCaseInbox?: boolean
  hasUsCases?: boolean
  productMappings?: string[]
  imageTarget?: ImageTarget | null
  usTotals?: { total: number, ended: number, closed: number, reopened: number } | null
}

export type Command =
  | { action: 'claim' | 'transfer' | 'release', reason: Reason }
  | { action: 'start', mode: Mode }
  | { action: 'save', draft: string, adoptedRunId: string | null }
  | { action: 'late', runId: string }

function payload(task: Ticket, command: Command) {
  if (command.action === 'late') return { runId: command.runId }
  const requestId = crypto.randomUUID()
  const version = task.generation.version
  switch (command.action) {
    case 'start': return { requestId, version, evidenceRevision: task.evidenceRevision, mode: command.mode }
    case 'save': return { requestId, version, draft: command.draft, adoptedRunId: command.adoptedRunId }
    default: return { requestId, revision: task.revision, reason: command.reason }
  }
}

export function writeNotice(status: number, path: string, body: object) {
  if (path.startsWith('/api/demo/cases/us/') && 'action' in body && body.action === 'END') {
    if (status === 403) return '经办状态或办理权限已变更，请刷新后核对当前经办人和授权。'
    if (status === 409) return '工单或经办状态已变更，请刷新后核对当前经办人和沟通记录。'
  }
  if (status === 409 && path.startsWith('/api/demo/cases/us/') && 'action' in body
    && (body.action === 'LINK' || body.action === 'REVIEW')) {
    return '工单或供货依据已变更，请刷新后核对供货时段和本单关联。'
  }
  if (status === 403) return '办理权限已变更，请核对当前授权。'
  if (status !== 409) return '本次操作未保存，请检查输入。'
  if (['/api/demo/cases/sync', '/api/demo/cases/us/sync'].includes(path)) {
    return '同步遇到来源冲突，冲突工单未改动。请核对其余工单的最新记录。'
  }
  return '事项已变更或有调用待核实，请核对最新记录。'
}

const sessionKey = 'workbench.collaboration'

export function useDesk<ImageTarget = unknown>() {
  const enabled = new URLSearchParams(location.search).get('demo') === '1'
  const desk = shallowRef<Desk<ImageTarget>>()
  const busy = ref(false)
  const notice = ref('')
  let credential = ''
  const controllers = new Map<string, AbortController>()
  const checking = ref(false)
  let recheckAfterWrite = false
  let mainRead: 'product' | 'case' | undefined
  let handlingCaseFocus = false
  let writing = false

  function abortAll() {
    for (const c of controllers.values()) c.abort()
    controllers.clear()
  }

  function remember(value: string) {
    credential = value
    try {
      if (value) sessionStorage.setItem(sessionKey, value)
      else sessionStorage.removeItem(sessionKey)
    } catch { /* The current page can still use its in-memory session. */ }
  }

  function signOut(message = '') {
    abortAll()
    checking.value = false
    mainRead = undefined
    recheckAfterWrite = false
    writing = false
    busy.value = false
    desk.value = undefined
    notice.value = message
    remember('')
  }

  // Reads may supersede reads within their own scope. A pending write must settle before another request.
  async function request<T>(path: string, accept: (data: T) => void, body?: object,
                            readArtifact?: (response: Response) => Promise<T>,
                            source: 'main' | 'case' | 'corrections' = 'main', onDenied?: () => void): Promise<boolean> {
    if (!enabled || !credential || writing || (body && busy.value)) return false
    const scope = source === 'corrections' ? source : 'main'
    controllers.get(scope)?.abort()
    const controller = new AbortController()
    controllers.set(scope, controller)
    if (scope === 'main') {
      checking.value = path === '/api/demo/desk'
      if (body) mainRead = undefined
      else if (source === 'case') mainRead = 'case'
      else mainRead = onDenied ? 'product' : undefined
    }
    busy.value = true
    writing = !!body
    const timeout = window.setTimeout(() => controller.abort(), 15000)
    try {
      const response = await fetch(path, {
        method: body ? 'POST' : 'GET',
        headers: {
          Authorization: 'Bearer ' + credential,
          ...(body && { 'Content-Type': 'application/json' }),
        },
        credentials: 'omit', cache: 'no-store', redirect: 'error', mode: 'same-origin',
        signal: controller.signal, body: body && JSON.stringify(body),
      })
      if (controllers.get(scope) !== controller) return false
      if (response.status === 401) {
        signOut('临时口令无效或已过期，请重新输入。')
        return false
      }
      // A denied shop or artifact does not invalidate the session. Never replay a write.
      if (response.status === 403 && onDenied) {
        onDenied()
        if (!body) return false
      }
      if (readArtifact && [403, 409].includes(response.status)) return false
      if (!body && response.status === 400) {
        notice.value = '查询参数无效，请检查输入。'
        return false
      }
      if (body && [400, 403, 409].includes(response.status)) {
        notice.value = writeNotice(response.status, path, body)
        writing = false
        await reload()
        return false
      }
      if (response.status === 403) {
        signOut('资料访问权限已变更，请重新进入或联系管理员补充授权。')
        return false
      }
      if (!response.ok) throw new Error()
      const result: T = readArtifact ? await readArtifact(response) : await response.json()
      if (controllers.get(scope) !== controller) return false
      accept(result)
      return true
    } catch (error) {
      if (controllers.get(scope) === controller) {
        const interrupted = controller.signal.aborted ||
          (error instanceof DOMException || error instanceof Error) && error.name === 'AbortError'
        if (scope === 'main' && mainRead === 'product' && interrupted) {
          notice.value = '商品读取已中断，请刷新核对当前权限。'
          return false
        }
        signOut(body ? '本次提交结果未知。请重新进入并核对记录，勿重复提交。' : '无法读取协作记录，请确认本机演示服务已启动。')
      }
      return false
    } finally {
      clearTimeout(timeout)
      if (controllers.get(scope) === controller) {
        controllers.delete(scope)
        if (scope === 'main') {
          checking.value = false
          mainRead = undefined
        }
        if (body) writing = false
      }
      busy.value = controllers.size > 0 || writing
      if (body && recheckAfterWrite && desk.value && !writing) void reload()
    }
  }

  function acceptDesk(result: Desk<ImageTarget>) {
    if (!['op', 'cs'].includes(result.actor) || !result.merchant || !Array.isArray(result.tasks)) throw new Error()
    desk.value = result
  }

  function reload() {
    // Navigation and focus share one deferred check. Never replay the write.
    recheckAfterWrite = writing
    return request('/api/demo/desk', acceptDesk)
  }

  // Task-specific responses share the session, cancellation and write lock, but never replace the desk.
  async function resource<T>(task: Ticket,
                             name: 'imports' | 'review' | 'decisions' | 'supply' | 'resolve' | 'copies' | 'questions' | 'display' | 'cutover',
                             body?: object, mapping?: string,
                             scope?: { accept: (page: T) => void, denied: () => void }) {
    if (!desk.value?.tasks.includes(task)) return
    if (body) notice.value = ''
    let result: T | undefined
    const path = '/api/demo/tasks/' + encodeURIComponent(task.id) + '/' + name
    await request<T>(mapping ? path + '?mapping=' + encodeURIComponent(mapping) : path, data => {
      // Reconcile an accepted response before releasing the write lock or rechecking on focus.
      scope?.accept(data)
      result = data
    }, body, undefined, 'main', scope?.denied)
    return result
  }

  async function observation<T>(task: Ticket, mapping: string, reference: string) {
    if (!desk.value?.tasks.includes(task) || !task.canReadMaterials || !mapping ||
        !/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/.test(reference)) return
    const path = '/api/demo/tasks/' + encodeURIComponent(task.id) + '/display/observations/' +
      reference + '?mapping=' + encodeURIComponent(mapping)
    // A citation can be stale even when the shop is still readable. Distinguish an explicit
    // denial (null) from a superseded read (undefined) without treating either as a lost login.
    let result: T | null | undefined
    await request<T>(path, data => { result = data }, undefined, response => response.json(),
      'main', () => { result = null })
    return result
  }

  // Authorization is sent only to the live endpoint, never put into a URL or saved alongside a file.
  async function downloadFile(task: Ticket, mapping: string, id: string, name: string) {
    if (busy.value || !desk.value?.tasks.includes(task)) return false
    notice.value = ''
    const path = '/api/demo/tasks/' + encodeURIComponent(task.id) + '/copies/' +
      encodeURIComponent(mapping) + '/files/' + encodeURIComponent(id)
    return saveFile(path, name)
  }

  async function caseResource<T>(parts: string[], body?: object, query?: Record<string, string>) {
    // The active case panel reads again when the new desk arrives.
    if (!desk.value || checking.value) return
    if (body) notice.value = ''
    let result: T | undefined
    const base = ['/api/demo/cases', ...parts.map(encodeURIComponent)].join('/')
    const search = query ? new URLSearchParams(query).toString() : ''
    const path = search ? base + '?' + search : base
    const source = parts[0] === 'corrections' ? 'corrections' : 'case'
    await request<T>(path, data => {
      if (!recheckAfterWrite) result = data
    }, body, undefined, source)
    return result
  }

  async function caseFile(id: string, type: 'attachment' | 'export', name: string) {
    if (busy.value || !desk.value) return false
    return saveFile('/api/demo/cases/' + encodeURIComponent(id) + '/' + type, name)
  }

  function saveFile(path: string, name: string) {
    return request<Blob>(path, file => {
      const link = document.createElement('a')
      const url = URL.createObjectURL(file)
      link.href = url
      link.download = name
      link.click()
      window.setTimeout(() => URL.revokeObjectURL(url), 1000)
    }, undefined, response => response.blob())
  }

  async function signIn(code: string) {
    if (busy.value || !code.trim()) return
    credential = code.trim()
    notice.value = ''
    if (await reload()) remember(credential)
  }

  function submit(task: Ticket, command: Command) {
    if (busy.value || !desk.value?.tasks.includes(task)) return
    notice.value = ''
    return request('/api/demo/tasks/' + encodeURIComponent(task.id) + '/' + command.action, acceptDesk, payload(task, command))
  }

  function resume() {
    if (!desk.value || handlingCaseFocus) return
    if (writing || !busy.value || mainRead === 'product' || checking.value) {
      void reload()
      return
    }
    const boardOnly = !controllers.has('main') && controllers.has('corrections')
    if (mainRead !== 'case' && !boardOnly) return

    // Retire the queue/detail and corrections together. Only coalesce synchronous focus events.
    abortAll()
    handlingCaseFocus = true
    queueMicrotask(() => { handlingCaseFocus = false })
    void reload()
  }

  if (enabled) {
    onMounted(() => {
      try { credential = sessionStorage.getItem(sessionKey) || '' } catch { /* Enter a code manually. */ }
      if (credential) void reload()
      window.addEventListener('focus', resume)
    })
    onUnmounted(() => {
      window.removeEventListener('focus', resume)
      abortAll()
    })
  }
  return { enabled, desk, busy, checking, notice, signIn, signOut, reload, submit, resource, observation, downloadFile, caseResource, caseFile }
}
