import { createApp, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import AccessSettingsPanel from './AccessSettingsPanel.vue'

let app: ReturnType<typeof createApp>

const MERCHANT = '11111111-1111-1111-1111-111111111111'
const STORE = '22222222-2222-2222-2222-222222222222'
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

async function clickText(label: string) {
  const btn = [...document.querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent?.includes(label))!
  btn.click()
  await nextTick()
  await new Promise(resolve => setTimeout(resolve, 0))
  await nextTick()
}

afterEach(() => {
  app?.unmount()
  document.body.replaceChildren()
  sessionStorage.clear()
  localStorage.clear()
  vi.unstubAllGlobals()
})

it('挂载时不主动发请求，非法 UUID 在前端拦截，403 时清晰提示默认拒绝', async () => {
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
})

it('支持本地正式登录、多店字段授权、即时撤权并刷新审计，令牌不写入浏览器持久化存储', async () => {
  let grantList = [] as Array<Record<string, unknown>>
  let auditList = [] as Array<Record<string, unknown>>

  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    const method = init?.method ?? 'GET'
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
      return Response.json(grantList)
    }
    if (url.startsWith('/api/v1/admin/access/audit?') && method === 'GET') {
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

  await fill('storeId', STORE)
  await fill('targetSubjectId', MEMBER)
  await fill('objectId', OBJ)
  await fill('reason', '交接临时授权')
  await clickText('授予字段权限')

  expect(document.querySelector('table[aria-label="当前字段授权列表"]')?.textContent).toContain(OBJ)
  expect(document.querySelector('table[aria-label="授权变更审计日志"]')?.textContent).toContain('GRANT')

  await clickText('立即撤权')
  expect(document.querySelector('table[aria-label="当前字段授权列表"]')).toBeNull()
  expect(document.querySelector('table[aria-label="授权变更审计日志"]')?.textContent).toContain('REVOKE')
})

it('支持 OIDC 登录与吊销全部会话并立即清理内存状态', async () => {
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
    if (url === '/api/v1/auth/revoke-all') {
      expect((init?.headers as Record<string, string>).Authorization).toBe('Bearer wb_oidc_mem_token')
      return Response.json({ tokenVersion: 2 })
    }
    return new Response(null, { status: 404 })
  })
  vi.stubGlobal('fetch', fetchMock)

  mountPanel()
  await clickText('OIDC 令牌')
  await fill('idToken', 'header.payload.sig')
  await clickText('OIDC 登录')
  expect(document.body.textContent).toContain('OIDC Operator（OIDC）')

  await clickText('吊销全部会话')
  expect(document.body.textContent).toContain('tokenVersion=2')
  expect(document.body.textContent).not.toContain('OIDC Operator')
})
