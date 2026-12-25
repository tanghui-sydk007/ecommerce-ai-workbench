import { createApp, defineComponent, h, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import AccessSettingsPanel from './AccessSettingsPanel.vue'
import AiRuntimePanel from './AiRuntimePanel.vue'
import { clearFormalSession, formalSession, setFormalSession } from './sessionStore'

let app: ReturnType<typeof createApp>

const MERCHANT = '11111111-1111-1111-1111-111111111111'
const STORE_A = '22222222-2222-2222-2222-22222222222A'
const STORE_B = '22222222-2222-2222-2222-22222222222B'
const ADMIN = '33333333-3333-3333-3333-333333333333'
const OBJ = '55555555-5555-5555-5555-55555555555C'

function mountPanel() {
  app = createApp(AiRuntimePanel)
  app.mount(document.body)
}

function signInForTest() {
  setFormalSession({
    sessionId: '66666666-6666-6666-6666-666666666666',
    accessToken: 'wb_ai_mem_token',
    merchantId: MERCHANT,
    subjectId: ADMIN,
    displayName: 'AI Operator',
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

it('支持登记草稿、试跑、激活、执行、查看审计与退场全流程，切店清空旧结果，401 清空共享会话', async () => {
  let capStatus: 'DRAFT' | 'TRIALED' | 'ACTIVE' | 'RETIRED' = 'DRAFT'
  let capCreated = false
  const auditRows: Array<Record<string, unknown>> = []
  let forceStatus: number | null = null

  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    const method = init?.method ?? 'GET'
    expect(init?.credentials).toBe('omit')
    expect(init?.cache).toBe('no-store')
    expect(init?.redirect).toBe('error')
    expect(init?.mode).toBe('same-origin')
    expect((init?.headers as Record<string, string>).Authorization).toBe('Bearer wb_ai_mem_token')

    if (forceStatus) {
      return new Response(JSON.stringify({ error: 'forced' }), { status: forceStatus })
    }

    if (url === '/api/v1/ai/capabilities' && method === 'POST') {
      capCreated = true
      capStatus = 'DRAFT'
      return Response.json({
        storeId: STORE_A.toLowerCase(),
        code: 'spec.extract',
        version: 'v1',
        workspace: 'PRODUCT',
        purpose: 'SPEC_REVIEW',
        allowedFields: ['SUMMARY'],
        tier: 'FAST',
        providerMode: 'FIXED_OFFLINE',
        maxUnits: 5,
        status: capStatus,
        createdBy: ADMIN,
        trialedBy: null,
        activatedBy: null,
        trialObjectId: null,
        trialEvidenceRevision: null,
        createdAt: '2026-12-24T10:00:00Z',
        updatedAt: '2026-12-24T10:00:00Z',
      })
    }
    if (url.startsWith('/api/v1/ai/capabilities?') && method === 'GET') {
      return Response.json(capCreated ? [{
        storeId: STORE_A.toLowerCase(),
        code: 'spec.extract',
        version: 'v1',
        workspace: 'PRODUCT',
        purpose: 'SPEC_REVIEW',
        allowedFields: ['SUMMARY'],
        tier: 'FAST',
        providerMode: 'FIXED_OFFLINE',
        maxUnits: 5,
        status: capStatus,
        createdBy: ADMIN,
        trialedBy: capStatus === 'DRAFT' ? null : ADMIN,
        activatedBy: capStatus === 'ACTIVE' || capStatus === 'RETIRED' ? ADMIN : null,
        trialObjectId: OBJ.toLowerCase(),
        trialEvidenceRevision: 2,
        createdAt: '2026-12-24T10:00:00Z',
        updatedAt: '2026-12-24T10:00:00Z',
      }] : [])
    }
    if (url === '/api/v1/ai/capabilities/spec.extract/v1/trial' && method === 'POST') {
      capStatus = 'TRIALED'
      const res = {
        auditId: '77777777-7777-7777-7777-777777777771',
        operationMode: 'TRIAL',
        capabilityCode: 'spec.extract',
        capabilityVersion: 'v1',
        evidenceRevision: 2,
        tier: 'FAST',
        resolvedProvider: 'fixed-offline:fast',
        prunedFields: ['summary.customerEmail'],
        inputDigest: 'a'.repeat(64),
        status: 'SUCCEEDED',
        outputText: 'synthetic trial ok',
        fallbackReason: null,
        unitsCharged: 1,
        createdAt: '2026-12-24T10:01:00Z',
      }
      auditRows.unshift(res)
      return Response.json(res)
    }
    if (url === '/api/v1/ai/capabilities/spec.extract/v1/activate' && method === 'POST') {
      capStatus = 'ACTIVE'
      return Response.json({ code: 'spec.extract', version: 'v1', status: capStatus })
    }
    if (url === '/api/v1/ai/capabilities/spec.extract/v1/execute' && method === 'POST') {
      const res = {
        auditId: '77777777-7777-7777-7777-777777777772',
        operationMode: 'EXECUTE',
        capabilityCode: 'spec.extract',
        capabilityVersion: 'v1',
        evidenceRevision: 2,
        tier: 'FAST',
        resolvedProvider: 'fixed-offline:fast',
        prunedFields: [],
        inputDigest: 'b'.repeat(64),
        status: 'SUCCEEDED',
        outputText: 'synthetic execute ok',
        fallbackReason: null,
        unitsCharged: 1,
        createdAt: '2026-12-24T10:02:00Z',
      }
      auditRows.unshift(res)
      return Response.json(res)
    }
    if (url === '/api/v1/ai/capabilities/spec.extract/v1/retire' && method === 'POST') {
      capStatus = 'RETIRED'
      return Response.json({ code: 'spec.extract', version: 'v1', status: capStatus })
    }
    if (url.startsWith('/api/v1/ai/audit?') && method === 'GET') {
      return Response.json(auditRows)
    }
    return new Response(null, { status: 404 })
  })
  vi.stubGlobal('fetch', fetchMock)

  signInForTest()
  mountPanel()
  await nextTick()

  // Invalid UUID blocked client-side before any fetch.
  await fillInput('aiStoreId', 'bad-uuid')
  await clickText('登记能力草稿')
  expect(fetchMock).not.toHaveBeenCalled()
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('合法的 storeId')

  // Register DRAFT -> Trial -> Activate -> Execute -> Retire.
  await fillInput('aiStoreId', STORE_A)
  await fillInput('aiObjectId', OBJ)
  await clickText('登记能力草稿')
  expect(document.querySelector('table[aria-label="AI 能力版本列表"]')?.textContent).toContain('DRAFT')

  // Invalid JSON payload blocked client-side on trial.
  await fillInput('aiSectionsJson', '{broken')
  await clickText('试跑')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('合法的 JSON')

  await fillInput('aiSectionsJson', '{"SUMMARY":{"title":"Cable Tray B2"}}')
  await clickText('试跑')
  expect(document.querySelector('table[aria-label="AI 能力版本列表"]')?.textContent).toContain('TRIALED')
  expect(document.querySelector('[aria-label="最近一次运行结果"]')?.textContent).toContain('summary.customerEmail')

  await clickText('激活')
  expect(document.querySelector('table[aria-label="AI 能力版本列表"]')?.textContent).toContain('ACTIVE')

  await clickText('执行')
  expect(document.querySelector('[aria-label="最近一次运行结果"]')?.textContent).toContain('synthetic execute ok')
  expect(document.querySelector('table[aria-label="AI 运行审计记录"]')?.textContent).toContain('EXECUTE')

  await clickText('退场')
  expect(document.querySelector('table[aria-label="AI 能力版本列表"]')?.textContent).toContain('RETIRED')

  // Switching storeId clears stale capabilities & audit tables immediately.
  await fillInput('aiStoreId', STORE_B)
  expect(document.querySelector('table[aria-label="AI 能力版本列表"]')).toBeNull()
  expect(document.querySelector('table[aria-label="AI 运行审计记录"]')).toBeNull()

  // 401 clears shared formalSession so the entire settings console returns to signed-out state.
  forceStatus = 401
  await clickText('查询能力目录与审计')
  expect(formalSession.value).toBeNull()
})

it('跨面板联动：登录后解锁 AI 面板，AI 面板 401 清除原会话绿条并展示 401 告警，退出重置 AI 表单', async () => {
  let aiStatus = 401
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    const method = init?.method ?? 'GET'
    if (url === '/api/v1/auth/oidc' && method === 'POST') {
      return Response.json({
        sessionId: '88888888-8888-8888-8888-888888888888',
        accessToken: 'wb_shared_cross_panel',
        merchantId: MERCHANT,
        subjectId: ADMIN,
        displayName: 'Admin A',
        authMethod: 'OIDC',
        expiresAt: '2026-12-25T00:00:00Z',
      })
    }
    if (url === '/api/v1/auth/logout' && method === 'POST') {
      return Response.json({ revoked: true })
    }
    if (url.startsWith('/api/v1/ai/')) {
      if (aiStatus !== 200) {
        return new Response(JSON.stringify({ error: 'err' }), { status: aiStatus })
      }
      return Response.json([])
    }
    return new Response(null, { status: 404 })
  })
  vi.stubGlobal('fetch', fetchMock)

  const Combined = defineComponent({
    render: () => h('div', [h(AccessSettingsPanel), h(AiRuntimePanel)]),
  })
  app = createApp(Combined)
  app.mount(document.body)

  await clickText('OIDC 令牌')
  await fillInput('idToken', 'jwt-token')
  await clickText('OIDC 登录')
  expect(document.body.textContent).toContain('已建立正式会话（OIDC）：Admin A')
  expect(document.querySelector('[aria-label="AI 能力目录与受控运行底座"]')).not.toBeNull()

  // 401 in AiRuntimePanel clears session, hides AI panel, wipes Admin A green banner, and surfaces 401 alert.
  await fillInput('aiStoreId', STORE_A)
  await fillInput('aiObjectId', OBJ)
  await clickText('查询能力目录与审计')
  expect(formalSession.value).toBeNull()
  expect(document.querySelector('[aria-label="AI 能力目录与受控运行底座"]')).toBeNull()
  expect(document.body.textContent).not.toContain('已建立正式会话（OIDC）：Admin A')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('会话已失效')

  // Sign in again, type into AI form, then sign out in AccessSettingsPanel -> AI form resets cleanly.
  aiStatus = 200
  await clickText('OIDC 令牌')
  await fillInput('idToken', 'jwt-token-2')
  await clickText('OIDC 登录')
  await fillInput('aiStoreId', STORE_A)
  await clickText('退出当前会话')
  expect(formalSession.value).toBeNull()

  await clickText('OIDC 令牌')
  await fillInput('idToken', 'jwt-token-3')
  await clickText('OIDC 登录')
  expect(document.querySelector<HTMLInputElement>('input[name="aiStoreId"]')?.value).toBe('')
})

it('防重入双提交、409 冲突提示、FALLBACK_MANUAL 降级展示与部分失败提示', async () => {
  let postCount = 0
  let resolvePost!: (res: Response) => void
  let phase: 'pending-register' | 'conflict-409' | 'fallback-manual' | 'refresh-500' = 'pending-register'

  const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    const method = init?.method ?? 'GET'
    if (url === '/api/v1/ai/capabilities' && method === 'POST') {
      postCount += 1
      if (phase === 'conflict-409') {
        return Promise.resolve(new Response(JSON.stringify({ error: 'conflict' }), { status: 409 }))
      }
      return new Promise<Response>(resolve => { resolvePost = resolve })
    }
    if (url.endsWith('/execute') && method === 'POST') {
      return Promise.resolve(Response.json({
        auditId: '99999999-9999-9999-9999-999999999991',
        operationMode: 'EXECUTE',
        capabilityCode: 'spec.extract',
        capabilityVersion: 'v1',
        evidenceRevision: 2,
        tier: 'FAST',
        resolvedProvider: 'openai-compatible:fast',
        prunedFields: [],
        inputDigest: 'c'.repeat(64),
        status: 'FALLBACK_MANUAL',
        outputText: null,
        fallbackReason: 'Provider timeout',
        unitsCharged: 0,
        createdAt: '2026-12-24T10:05:00Z',
      }))
    }
    if (url.startsWith('/api/v1/ai/capabilities?') || url.startsWith('/api/v1/ai/audit?')) {
      if (phase === 'refresh-500') {
        return Promise.resolve(new Response('boom', { status: 500 }))
      }
      if (url.startsWith('/api/v1/ai/capabilities?')) {
        return Promise.resolve(Response.json([{
          storeId: STORE_A.toLowerCase(),
          code: 'spec.extract',
          version: 'v1',
          workspace: 'PRODUCT',
          purpose: 'SPEC_REVIEW',
          allowedFields: ['SUMMARY'],
          tier: 'FAST',
          providerMode: 'OPENAI_COMPATIBLE',
          maxUnits: 5,
          status: 'ACTIVE',
          createdBy: ADMIN,
          trialedBy: ADMIN,
          activatedBy: ADMIN,
          trialObjectId: OBJ.toLowerCase(),
          trialEvidenceRevision: 2,
          createdAt: '2026-12-24T10:00:00Z',
          updatedAt: '2026-12-24T10:00:00Z',
        }]))
      }
      return Promise.resolve(Response.json([]))
    }
    return Promise.resolve(new Response(null, { status: 404 }))
  })
  vi.stubGlobal('fetch', fetchMock)

  signInForTest()
  mountPanel()
  await nextTick()
  await fillInput('aiStoreId', STORE_A)
  await fillInput('aiObjectId', OBJ)

  // Same-tick double click fires only 1 POST.
  const regBtn = [...document.querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent?.trim() === '登记能力草稿')!
  regBtn.click()
  regBtn.click()
  expect(postCount).toBe(1)

  // Complete POST while refresh fails with 500 -> partial-failure alert.
  phase = 'refresh-500'
  resolvePost(Response.json({ code: 'spec.extract', version: 'v1', status: 'DRAFT' }))
  await nextTick()
  await new Promise(resolve => setTimeout(resolve, 0))
  await nextTick()
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('能力草稿已登记，但刷新列表失败')

  // 409 conflict surfaces conflict alert.
  phase = 'conflict-409'
  await clickText('登记能力草稿')
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('状态冲突')

  // FALLBACK_MANUAL displays fallbackReason cleanly.
  phase = 'fallback-manual'
  await clickText('查询能力目录与审计')
  await clickText('执行')
  expect(document.querySelector('[aria-label="最近一次运行结果"]')?.textContent).toContain('Provider timeout')
})
