import { createApp, defineComponent, h, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import AccessSettingsPanel from './AccessSettingsPanel.vue'
import ConnectorPanel from './ConnectorPanel.vue'
import { clearFormalSession, formalSession, setFormalSession } from './sessionStore'

let app: ReturnType<typeof createApp>

const MERCHANT = '11111111-1111-1111-1111-111111111111'
const STORE_A = '22222222-2222-2222-2222-22222222222A'
const STORE_B = '22222222-2222-2222-2222-22222222222B'
const ADMIN = '33333333-3333-3333-3333-333333333333'
const OBJ = '55555555-5555-5555-5555-55555555555C'

function mountPanel() {
  app = createApp(ConnectorPanel)
  app.mount(document.body)
}

function signInForTest() {
  setFormalSession({
    sessionId: '66666666-6666-6666-6666-666666666666',
    accessToken: 'wb_conn_mem_token',
    merchantId: MERCHANT,
    subjectId: ADMIN,
    displayName: 'Connector Operator',
    authMethod: 'LOCAL',
    expiresAt: '2026-12-25T00:00:00Z',
  })
}

async function fillInput(name: string, value: string) {
  const el = document.querySelector<HTMLInputElement | HTMLTextAreaElement>(`[name="${name}"]`)!
  el.value = value
  el.dispatchEvent(new Event('input'))
  await nextTick()
}

async function clickText(label: string) {
  const btn = [...document.querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent?.trim() === label)!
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

it('未登录时不渲染且不发起任何请求', () => {
  const fetchMock = vi.fn()
  vi.stubGlobal('fetch', fetchMock)

  mountPanel()
  expect(document.body.textContent?.trim()).toBe('')
  expect(fetchMock).not.toHaveBeenCalled()
})

it('支持注册连接器、批量入库、查看信封与冲突、暂停恢复吊销，切店清空旧结果', async () => {
  let connCreated = false
  let connStatus: 'ACTIVE' | 'PAUSED' | 'REVOKED' = 'ACTIVE'
  let ingested = false

  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    const method = init?.method ?? 'GET'
    expect(init?.credentials).toBe('omit')
    expect(init?.cache).toBe('no-store')
    expect(init?.redirect).toBe('error')
    expect(init?.mode).toBe('same-origin')
    expect((init?.headers as Record<string, string>).Authorization).toBe('Bearer wb_conn_mem_token')

    if (url === '/api/v1/connectors/connections' && method === 'POST') {
      connCreated = true
      connStatus = 'ACTIVE'
      return Response.json({
        storeId: STORE_A.toLowerCase(),
        connectionId: 'odoo-sandbox-main',
        sourceSystem: 'odoo-sandbox',
        adapterKind: 'ODOO_SANDBOX',
        status: connStatus,
        createdBy: ADMIN,
        createdAt: '2026-12-24T10:00:00Z',
        updatedAt: '2026-12-24T10:00:00Z',
      })
    }
    if (url.startsWith('/api/v1/connectors/connections?') && method === 'GET') {
      return Response.json(connCreated ? [{
        storeId: STORE_A.toLowerCase(),
        connectionId: 'odoo-sandbox-main',
        sourceSystem: 'odoo-sandbox',
        adapterKind: 'ODOO_SANDBOX',
        status: connStatus,
        createdBy: ADMIN,
        createdAt: '2026-12-24T10:00:00Z',
        updatedAt: '2026-12-24T10:00:00Z',
      }] : [])
    }
    if (url === '/api/v1/connectors/ingest' && method === 'POST') {
      ingested = true
      return Response.json({
        accepted: 1,
        deduplicated: 1,
        conflicted: 1,
        rejected: 0,
        results: [],
      })
    }
    if (url.startsWith('/api/v1/connectors/envelopes?') && method === 'GET') {
      return Response.json(ingested ? [{
        id: '77777777-7777-7777-7777-777777777777',
        connectionId: 'odoo-sandbox-main',
        recordType: 'catalog.lot',
        sourceSystem: 'odoo-sandbox',
        sourceEventId: 'lot-demo-001',
        sourceRevision: 'rev-1',
        dataClass: 'SANDBOX',
        locator: 'odoo://stock.lot/lot-demo-001',
        observedAt: '2026-12-12T00:00:00Z',
        receivedAt: '2026-12-12T00:01:00Z',
        ingestedAt: '2026-12-24T10:01:00Z',
        contentDigest: 'aaaabbbbccccddddeeee',
        payloadJson: '{}',
      }] : [])
    }
    if (url.startsWith('/api/v1/connectors/conflicts?') && method === 'GET') {
      return Response.json(ingested ? [{
        id: '88888888-8888-8888-8888-888888888888',
        connectionId: 'odoo-sandbox-main',
        recordType: 'catalog.lot',
        sourceSystem: 'odoo-sandbox',
        sourceEventId: 'lot-demo-001',
        sourceRevision: 'rev-1',
        existingDigest: 'aaaabbbbccccddddeeee',
        incomingDigest: '11112222333344445555',
        existingEnvelopeId: '77777777-7777-7777-7777-777777777777',
        detectedAt: '2026-12-24T10:02:00Z',
      }] : [])
    }
    if (url === '/api/v1/connectors/connections/odoo-sandbox-main/status' && method === 'PATCH') {
      const body = JSON.parse(String(init?.body))
      connStatus = body.status
      return Response.json({
        storeId: STORE_A.toLowerCase(),
        connectionId: 'odoo-sandbox-main',
        sourceSystem: 'odoo-sandbox',
        adapterKind: 'ODOO_SANDBOX',
        status: connStatus,
        createdBy: ADMIN,
        createdAt: '2026-12-24T10:00:00Z',
        updatedAt: '2026-12-24T10:03:00Z',
      })
    }
    return new Response(JSON.stringify({ error: 'unexpected' }), { status: 500 })
  })
  vi.stubGlobal('fetch', fetchMock)

  signInForTest()
  mountPanel()
  await nextTick()

  await fillInput('connStoreId', STORE_A)
  await fillInput('connObjectId', OBJ)

  expect(document.body.textContent).toContain('DEMO / TEST / LIVE / SANDBOX')
  expect(document.body.textContent).not.toContain('SYNTHETIC')

  // 1. Register connection
  await clickText('注册连接器')
  expect(document.body.textContent).toContain('已注册连接器 odoo-sandbox-main')
  expect(document.body.textContent).toContain('ACTIVE')

  // 2. Batch ingest envelopes
  await clickText('批量入库信封')
  expect(document.body.textContent).toContain('新增 1')
  expect(document.body.textContent).toContain('幂等去重 1')
  expect(document.body.textContent).toContain('修订冲突 1')
  expect(document.body.textContent).toContain('lot-demo-001 @ rev-1')
  expect(document.body.textContent).toContain('aaaabbbbcccc')
  expect(document.body.textContent).toContain('111122223333')

  // 3. Pause -> Resume -> Revoke
  await clickText('暂停')
  expect(document.body.textContent).toContain('PAUSED')
  await clickText('恢复')
  expect(document.body.textContent).toContain('ACTIVE')
  await clickText('吊销')
  expect(document.body.textContent).toContain('REVOKED')

  // 4. Switching store clears stale tables immediately
  await fillInput('connStoreId', STORE_B)
  expect(document.querySelector('table[aria-label="外部连接器列表"]')).toBeNull()
  expect(document.querySelector('table[aria-label="已入库信封列表"]')).toBeNull()
  expect(document.querySelector('table[aria-label="修订冲突日志"]')).toBeNull()
  expect(sessionStorage.length).toBe(0)
  expect(localStorage.length).toBe(0)
})

it('客户端校验拦截非法 UUID、非法连接器标识与非法 JSON 数组', async () => {
  const fetchMock = vi.fn()
  vi.stubGlobal('fetch', fetchMock)

  signInForTest()
  mountPanel()
  await nextTick()

  await fillInput('connStoreId', 'bad-uuid')
  await fillInput('connObjectId', OBJ)
  await clickText('查询连接器')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('UUID')

  await fillInput('connStoreId', STORE_A)
  await fillInput('connId', 'a')
  await clickText('注册连接器')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('连接器编号')

  await fillInput('connId', 'odoo-sandbox-main')
  await fillInput('connEnvelopesJson', '{"not":"array"}')
  await clickText('批量入库信封')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('非空的 JSON 数组')

  expect(fetchMock).not.toHaveBeenCalled()
})

it('跨面板 401 自动清空共享会话并在认证面板弹出过期提示且不残留旧状态', async () => {
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    if (url === '/api/v1/auth/login' && init?.method === 'POST') {
      return Response.json({
        sessionId: '66666666-6666-6666-6666-666666666666',
        accessToken: 'wb_conn_expiring_token',
        merchantId: MERCHANT,
        subjectId: ADMIN,
        displayName: 'Admin A',
        authMethod: 'LOCAL',
        expiresAt: '2026-12-25T00:00:00Z',
      })
    }
    if (url.startsWith('/api/v1/connectors/connections?')) {
      return new Response(JSON.stringify({ error: 'unauthorized' }), { status: 401 })
    }
    return new Response(JSON.stringify({ error: 'unexpected' }), { status: 500 })
  })
  vi.stubGlobal('fetch', fetchMock)

  const Host = defineComponent({
    setup() {
      return () => h('div', [h(AccessSettingsPanel), h(ConnectorPanel)])
    },
  })
  app = createApp(Host)
  app.mount(document.body)
  await nextTick()

  await fillInput('merchantId', MERCHANT)
  await fillInput('username', 'admin')
  await fillInput('password', 'StrongPass123!')
  const form = document.querySelector<HTMLFormElement>('form')!
  form.dispatchEvent(new Event('submit', { cancelable: true }))
  await nextTick()
  await new Promise(resolve => setTimeout(resolve, 0))
  await nextTick()
  expect(formalSession.value?.accessToken).toBe('wb_conn_expiring_token')
  expect(document.querySelector('[role="status"]')?.textContent).toContain('已建立正式会话')

  await fillInput('connStoreId', STORE_A)
  await fillInput('connObjectId', OBJ)
  await clickText('查询连接器')

  expect(formalSession.value).toBeNull()
  expect(document.querySelector('[aria-label="外部连接器与沙箱接入底座"]')).toBeNull()
  expect(document.querySelector('[role="status"]')).toBeNull()
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('会话已失效')
})

it('支持 409 冲突提示与并发重入防护', async () => {
  let releaseFirst!: () => void
  const firstPending = new Promise<void>(resolve => { releaseFirst = resolve })
  let postCount = 0

  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    if (url === '/api/v1/connectors/connections' && init?.method === 'POST') {
      postCount += 1
      await firstPending
      return new Response(JSON.stringify({ error: 'conflict' }), { status: 409 })
    }
    return new Response(JSON.stringify({ error: 'unexpected' }), { status: 500 })
  })
  vi.stubGlobal('fetch', fetchMock)

  signInForTest()
  mountPanel()
  await nextTick()

  await fillInput('connStoreId', STORE_A)
  await fillInput('connObjectId', OBJ)

  const registerBtn = [...document.querySelectorAll<HTMLButtonElement>('button')]
    .find(b => b.textContent?.trim() === '注册连接器')!
  registerBtn.click()
  registerBtn.click()
  await nextTick()

  releaseFirst()
  await new Promise(resolve => setTimeout(resolve, 0))
  await nextTick()

  expect(postCount).toBe(1)
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('冲突')
})
