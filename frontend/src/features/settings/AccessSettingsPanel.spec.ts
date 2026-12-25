import { createApp, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import { ApiError, loginOidc } from './accessApi'
import AccessSettingsPanel from './AccessSettingsPanel.vue'
import { clearFormalSession } from './sessionStore'

let app: ReturnType<typeof createApp>

const MERCHANT = '11111111-1111-1111-1111-111111111111'
const STORE_A = '22222222-2222-2222-2222-222222222222'
const STORE_B = '22222222-2222-2222-2222-222222222223'
const ADMIN = '33333333-3333-3333-3333-333333333333'
const MEMBER = '44444444-4444-4444-4444-444444444444'
const OBJ = '55555555-5555-5555-5555-555555555555'

function mountPanel() {
  app = createApp(AccessSettingsPanel)
  app.mount(document.body)
}

async function fill(name: string, value: string) {
  const input = document.querySelector<HTMLInputElement>(`input[name="${name}"]`)!
  input.value = value
  input.dispatchEvent(new Event('input'))
  await nextTick()
}

async function choose(ariaLabel: string, value: string) {
  const select = document.querySelector<HTMLSelectElement>(`select[aria-label="${ariaLabel}"]`)!
  select.value = value
  select.dispatchEvent(new Event('change'))
  await nextTick()
}

async function clickText(label: string) {
  const btn = [...document.querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent?.includes(label))!
  btn.click()
  await nextTick()
  await new Promise(resolve => setTimeout(resolve, 0))
  await nextTick()
}

afterEach(() => {
  app?.unmount()
  clearFormalSession()
  document.body.replaceChildren()
  sessionStorage.clear()
  localStorage.clear()
  vi.unstubAllGlobals()
})

it('挂载时不主动发请求，非法 UUID 在前端拦截，403 时清空密码并提示默认拒绝', async () => {
  const fetchMock = vi.fn(async () => new Response(JSON.stringify({ error: 'forbidden' }), { status: 403 }))
  vi.stubGlobal('fetch', fetchMock)

  mountPanel()
  expect(fetchMock).not.toHaveBeenCalled()

  await fill('merchantId', 'not-a-uuid')
  await fill('username', 'admin')
  await fill('password', 'secret')
  await clickText('正式登录')
  expect(fetchMock).not.toHaveBeenCalled()
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('合法的商家 UUID')

  await fill('merchantId', MERCHANT)
  await clickText('正式登录')
  expect(fetchMock).toHaveBeenCalledTimes(1)
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('fail-closed 403')
  // Secret input must be cleared even after non-401 sign-in failure.
  expect(document.querySelector<HTMLInputElement>('input[name="password"]')?.value).toBe('')
})

it('支持 6 类动作授权、即时撤权、切换店铺清空旧列表、403/401 清理与本地退出', async () => {
  let grantList = [] as Array<Record<string, unknown>>
  let auditList = [] as Array<Record<string, unknown>>
  let failQueryWith: number | null = null

  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    const method = init?.method ?? 'GET'
    expect(init?.credentials).toBe('omit')
    expect(init?.cache).toBe('no-store')
    expect(init?.redirect).toBe('error')
    expect(init?.mode).toBe('same-origin')

    if (url === '/api/v1/auth/login' && method === 'POST') {
      return Response.json({
        sessionId: '66666666-6666-6666-6666-666666666666',
        accessToken: 'wb_secret_in_memory_only',
        merchantId: MERCHANT,
        subjectId: ADMIN,
        displayName: 'Store Admin',
        authMethod: 'LOCAL',
        expiresAt: '2026-12-25T00:00:00Z',
      })
    }
    const headers = init?.headers as Record<string, string>
    expect(headers.Authorization).toBe('Bearer wb_secret_in_memory_only')

    if (url === '/api/v1/auth/logout' && method === 'POST') {
      return Response.json({ revoked: true })
    }
    if (url.startsWith('/api/v1/admin/access/grants') && method === 'POST') {
      const body = JSON.parse(String(init?.body))
      grantList = [{
        storeId: body.storeId,
        subjectId: body.targetSubjectId,
        workspace: body.workspace,
        objectId: body.objectId,
        field: body.field,
        action: body.action,
        createdAt: '2026-12-24T10:00:00Z',
      }]
      auditList = [{
        id: 1,
        storeId: body.storeId,
        actorId: ADMIN,
        targetSubjectId: body.targetSubjectId,
        workspace: body.workspace,
        objectId: body.objectId,
        field: body.field,
        action: body.action,
        mutation: 'GRANT',
        reason: body.reason,
        createdAt: '2026-12-24T10:00:00Z',
      }]
      return Response.json({ changed: true })
    }
    if (url.startsWith('/api/v1/admin/access/grants') && method === 'DELETE') {
      const body = JSON.parse(String(init?.body))
      grantList = []
      auditList = [{
        id: 2,
        storeId: body.storeId,
        actorId: ADMIN,
        targetSubjectId: body.targetSubjectId,
        workspace: body.workspace,
        objectId: body.objectId,
        field: body.field,
        action: body.action,
        mutation: 'REVOKE',
        reason: body.reason,
        createdAt: '2026-12-24T10:01:00Z',
      }, ...auditList]
      return Response.json({ changed: true })
    }
    if (url.startsWith('/api/v1/admin/access/grants?') && method === 'GET') {
      if (failQueryWith) return new Response(JSON.stringify({ error: 'denied' }), { status: failQueryWith })
      return Response.json(grantList)
    }
    if (url.startsWith('/api/v1/admin/access/audit?') && method === 'GET') {
      if (failQueryWith) return new Response(JSON.stringify({ error: 'denied' }), { status: failQueryWith })
      return Response.json(auditList)
    }
    return new Response(null, { status: 404 })
  })
  vi.stubGlobal('fetch', fetchMock)

  mountPanel()
  await fill('merchantId', MERCHANT)
  await fill('username', 'admin')
  await fill('password', 'Str0ngPass!2026')
  await clickText('正式登录')

  expect(document.body.textContent).toContain('Store Admin（LOCAL）')
  expect(sessionStorage.length).toBe(0)
  expect(localStorage.length).toBe(0)

  // Verify all 6 backend Action values are selectable (including EXPORT, REVIEW, READ_PUBLIC).
  const actionOptions = [...document.querySelectorAll<HTMLOptionElement>('select[aria-label="操作权限"] option')]
    .map(o => o.value)
  expect(actionOptions).toEqual(['READ', 'MODEL_INPUT', 'EXPORT', 'EDIT', 'REVIEW', 'READ_PUBLIC'])

  await fill('storeId', STORE_A)
  await fill('targetSubjectId', MEMBER)
  await fill('objectId', OBJ)
  await choose('操作权限', 'EXPORT')

  // Overlong reason (> 300 chars) blocked client-side.
  await fill('reason', '超'.repeat(301))
  await clickText('授予字段权限')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('300')

  await fill('reason', '交接导出授权')
  await clickText('授予字段权限')

  expect(document.querySelector('table[aria-label="当前字段授权列表"]')?.textContent).toContain('EXPORT')
  expect(document.body.textContent).toContain(STORE_A)

  // Changing targetSubjectId only clears grants while preserving store-level audit log.
  await fill('targetSubjectId', ADMIN)
  expect(document.querySelector('table[aria-label="当前字段授权列表"]')).toBeNull()
  expect(document.querySelector('table[aria-label="授权变更审计日志"]')).not.toBeNull()
  await fill('targetSubjectId', MEMBER)

  // Changing storeId immediately clears stale grants & audits so previous store cannot be mis-revoked.
  await fill('storeId', STORE_B)
  expect(document.querySelector('table[aria-label="当前字段授权列表"]')).toBeNull()
  expect(document.querySelector('table[aria-label="授权变更审计日志"]')).toBeNull()

  // Querying unauthorized Store B -> 403 keeps tables empty.
  failQueryWith = 403
  await clickText('查询授权与审计')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('403')
  expect(document.querySelector('table[aria-label="当前字段授权列表"]')).toBeNull()

  // Switch back to Store A, reload, verify overlong revoke reason blocked, then revoke with default reason.
  failQueryWith = null
  await fill('storeId', STORE_A)
  await clickText('查询授权与审计')
  expect(document.querySelector('table[aria-label="当前字段授权列表"]')?.textContent).toContain(OBJ)

  await fill('reason', '撤'.repeat(301))
  await clickText('立即撤权')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('300')

  await fill('reason', '')
  await clickText('立即撤权')
  expect(document.querySelector('table[aria-label="当前字段授权列表"]')).toBeNull()
  expect(document.querySelector('table[aria-label="授权变更审计日志"]')?.textContent).toContain('管理设置即时撤权')

  // Explicit logout calls /api/v1/auth/logout and clears session, login identity, and admin form inputs.
  await clickText('退出当前会话')
  expect(document.body.textContent).toContain('已退出当前正式会话')
  expect(document.body.textContent).not.toContain('Store Admin（LOCAL）')
  expect(document.querySelector<HTMLInputElement>('input[name="merchantId"]')?.value).toBe('')
  expect(document.querySelector<HTMLInputElement>('input[name="username"]')?.value).toBe('')
})

it('支持 OIDC 登录、切换认证页签清空凭据、401 自动清空表单与会话、吊销全部会话', async () => {
  let expireWith401 = false
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    if (url === '/api/v1/auth/oidc') {
      return Response.json({
        sessionId: '77777777-7777-7777-7777-777777777777',
        accessToken: 'wb_oidc_mem_token',
        merchantId: MERCHANT,
        subjectId: ADMIN,
        displayName: 'OIDC Operator',
        authMethod: 'OIDC',
        expiresAt: '2026-12-25T00:00:00Z',
      })
    }
    if (url.startsWith('/api/v1/admin/access/') && expireWith401) {
      return new Response(JSON.stringify({ error: 'unauthorized' }), { status: 401 })
    }
    if (url === '/api/v1/auth/revoke-all') {
      expect((init?.headers as Record<string, string>).Authorization).toBe('Bearer wb_oidc_mem_token')
      return Response.json({ tokenVersion: 2 })
    }
    return new Response(null, { status: 404 })
  })
  vi.stubGlobal('fetch', fetchMock)

  mountPanel()
  await fill('password', 'typed-before-switch')
  await clickText('OIDC 令牌')
  expect(document.querySelector<HTMLInputElement>('input[name="idToken"]')?.getAttribute('autocomplete')).toBe('off')
  await clickText('本地受控账号')
  expect(document.querySelector<HTMLInputElement>('input[name="password"]')?.value).toBe('')

  await clickText('OIDC 令牌')
  await fill('idToken', 'header.payload.sig')
  await clickText('OIDC 登录')
  expect(document.body.textContent).toContain('OIDC Operator（OIDC）')

  // 401 during authenticated request clears in-memory session AND admin form fields (no cross-session leakage).
  expireWith401 = true
  await fill('storeId', STORE_A)
  await fill('targetSubjectId', MEMBER)
  await fill('reason', 'Admin A sensitive note')
  await clickText('查询授权与审计')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('会话已失效')
  expect(document.body.textContent).not.toContain('OIDC Operator（OIDC）')

  // Sign back in as next operator: previous admin form inputs must be blank.
  expireWith401 = false
  await clickText('OIDC 令牌')
  await fill('idToken', 'header.payload.sig')
  await clickText('OIDC 登录')
  expect(document.querySelector<HTMLInputElement>('input[name="storeId"]')?.value).toBe('')
  expect(document.querySelector<HTMLInputElement>('input[name="targetSubjectId"]')?.value).toBe('')
  expect(document.querySelector<HTMLInputElement>('input[name="reason"]')?.value).toBe('')

  await clickText('吊销全部会话')
  expect(document.body.textContent).toContain('tokenVersion=2')
  expect(document.body.textContent).not.toContain('OIDC Operator')
})

it('防重入双提交、网络异常降级、部分失败提示与非 JSON 响应容错', async () => {
  let grantPosts = 0
  let resolveGrant!: (res: Response) => void
  let mode: 'pending-grant' | 'refresh-500' | 'net-error' | 'html-200' = 'pending-grant'

  const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    const method = init?.method ?? 'GET'
    if (url === '/api/v1/auth/oidc') {
      if (mode === 'html-200') {
        return Promise.resolve(new Response('<html>not json</html>', { status: 200 }))
      }
      if (mode === 'net-error') {
        return Promise.reject(new TypeError('Failed to fetch'))
      }
      return Promise.resolve(Response.json({
        sessionId: '88888888-8888-8888-8888-888888888888',
        accessToken: 'wb_guard_token',
        merchantId: MERCHANT,
        subjectId: ADMIN,
        displayName: 'Guard Admin',
        authMethod: 'OIDC',
        expiresAt: '2026-12-25T00:00:00Z',
      }))
    }
    if (url === '/api/v1/admin/access/grants' && method === 'POST') {
      grantPosts += 1
      if (mode === 'pending-grant') {
        return new Promise<Response>(resolve => { resolveGrant = resolve })
      }
      return Promise.resolve(Response.json({ changed: true }))
    }
    if (url.startsWith('/api/v1/admin/access/grants?') || url.startsWith('/api/v1/admin/access/audit?')) {
      if (mode === 'refresh-500') {
        return Promise.resolve(new Response('boom', { status: 500 }))
      }
      return Promise.resolve(Response.json([]))
    }
    if (url === '/api/v1/auth/revoke-all') {
      return Promise.reject(new TypeError('network down'))
    }
    if (url === '/api/v1/auth/logout') {
      return Promise.reject(new TypeError('network down'))
    }
    return Promise.resolve(new Response(null, { status: 404 }))
  })
  vi.stubGlobal('fetch', fetchMock)

  mountPanel()

  // Non-JSON 200 response surfaces structured ApiError message.
  mode = 'html-200'
  await clickText('OIDC 令牌')
  await fill('idToken', 'tok')
  await clickText('OIDC 登录')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('非有效 JSON')

  // Network error on login surfaces connection error.
  mode = 'net-error'
  await fill('idToken', 'tok')
  await clickText('OIDC 登录')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('无法连接后端服务')

  // Normal login, then fire two synchronous clicks on 授予字段权限 before Vue flushes :disabled.
  mode = 'pending-grant'
  await fill('idToken', 'tok')
  await clickText('OIDC 登录')
  await fill('storeId', STORE_A)
  await fill('targetSubjectId', MEMBER)
  await fill('objectId', OBJ)
  await fill('reason', '并发测试')

  const grantBtn = [...document.querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent?.includes('授予字段权限'))!
  grantBtn.click()
  grantBtn.click()
  expect(grantPosts).toBe(1)

  // Complete the in-flight grant while refresh fails with 500 -> partial-failure error.
  mode = 'refresh-500'
  resolveGrant(Response.json({ changed: true }))
  await nextTick()
  await new Promise(resolve => setTimeout(resolve, 0))
  await nextTick()
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('授权变更已提交，但刷新列表失败')

  // Network failure on revoke-all keeps session for retry; network failure on logout clears local session fail-closed.
  await clickText('吊销全部会话')
  expect(document.body.textContent).toContain('Guard Admin（OIDC）')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('无法连接后端服务')

  await clickText('退出当前会话')
  expect(document.body.textContent).not.toContain('Guard Admin（OIDC）')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('无法连接后端服务')
})

it('请求超时后中止并抛出结构化超时 ApiError，不永久锁死面板', async () => {
  const fetchMock = vi.fn((_input: RequestInfo | URL, init?: RequestInit) => new Promise<Response>((_resolve, reject) => {
    init?.signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')), { once: true })
  }))
  vi.stubGlobal('fetch', fetchMock)

  await expect(loginOidc('tok', { timeoutMs: 15 })).rejects.toMatchObject({
    status: 0,
    aborted: false,
    message: expect.stringContaining('超时'),
  })
  expect(new ApiError(0, 'x')).toBeInstanceOf(Error)
})

it('输入大写十六进制 UUID 时，撤权后与后端小写 UUID 规范化匹配并正确刷新列表', async () => {
  const UPPER_STORE = '22222222-2222-2222-2222-22222222222A'
  const UPPER_MEMBER = '44444444-4444-4444-4444-44444444444B'
  const UPPER_OBJ = '55555555-5555-5555-5555-55555555555C'
  let rows = [{
    storeId: UPPER_STORE.toLowerCase(),
    subjectId: UPPER_MEMBER.toLowerCase(),
    workspace: 'PRODUCT',
    objectId: UPPER_OBJ.toLowerCase(),
    field: 'ORIGINAL',
    action: 'READ',
    createdAt: '2026-12-24T10:00:00Z',
  }]

  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    const method = init?.method ?? 'GET'
    if (url === '/api/v1/auth/oidc') {
      return Response.json({
        sessionId: '99999999-9999-9999-9999-999999999999',
        accessToken: 'wb_hex_token',
        merchantId: MERCHANT,
        subjectId: ADMIN,
        displayName: 'Hex Admin',
        authMethod: 'OIDC',
        expiresAt: '2026-12-25T00:00:00Z',
      })
    }
    if (url.startsWith('/api/v1/admin/access/grants?') && method === 'GET') {
      return Response.json(rows)
    }
    if (url.startsWith('/api/v1/admin/access/audit?') && method === 'GET') {
      return Response.json([])
    }
    if (url === '/api/v1/admin/access/grants' && method === 'DELETE') {
      rows = []
      return Response.json({ changed: true })
    }
    return new Response(null, { status: 404 })
  })
  vi.stubGlobal('fetch', fetchMock)

  mountPanel()
  await clickText('OIDC 令牌')
  await fill('idToken', 'tok')
  await clickText('OIDC 登录')

  await fill('storeId', UPPER_STORE)
  await fill('targetSubjectId', UPPER_MEMBER)
  await clickText('查询授权与审计')
  expect(document.querySelector('table[aria-label="当前字段授权列表"]')?.textContent).toContain(UPPER_OBJ.toLowerCase())

  await clickText('立即撤权')
  expect(document.querySelector('table[aria-label="当前字段授权列表"]')).toBeNull()
  expect(document.querySelector('[role="status"]')?.textContent).toContain('已即时撤权')
})
