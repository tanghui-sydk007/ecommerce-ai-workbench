import { createApp, h, nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import AccessSettingsPanel from './AccessSettingsPanel.vue'
import AiRuntimePanel from './AiRuntimePanel.vue'
import ConnectorPanel from './ConnectorPanel.vue'
import { clearFormalSession, formalSession, setFormalSession } from './sessionStore'

const store = '22222222-2222-2222-2222-222222222222'
const target = '44444444-4444-4444-4444-444444444444'
const panels = [
  { button: '查询授权与审计', fields: ['storeId', 'targetSubjectId'], paths: ['grants', 'audit'], done: '已同步 0 条字段授权' },
  { button: '查询能力目录与审计', fields: ['aiStoreId', 'aiObjectId'], paths: ['capabilities', 'audit'], done: '已加载 0 个能力版本' },
  { button: '查看信封与冲突', fields: ['connStoreId', 'connObjectId'], paths: ['envelopes', 'conflicts'], done: '已入库 0 条信封' },
] as const

interface Read {
  path: string
  signal: AbortSignal
  reply: (status: number) => void
}

let app: ReturnType<typeof createApp> | undefined
let reads: Read[]
const settle = () => new Promise(resolve => setTimeout(resolve, 0))

function click(label: string) {
  const button = [...document.querySelectorAll('button')].find(b => b.textContent.trim() === label)!
  expect(button.disabled).toBe(false)
  button.click()
}

beforeEach(() => {
  reads = []
  setFormalSession({
    sessionId: '66666666-6666-6666-6666-666666666666', accessToken: 'local-test-session',
    merchantId: '11111111-1111-1111-1111-111111111111', subjectId: '33333333-3333-3333-3333-333333333333',
    displayName: '合成账号', authMethod: 'LOCAL', expiresAt: '2030-01-01T00:00:00Z',
  })
  vi.stubGlobal('fetch', (url: string, init: RequestInit) => {
    const path = new URL(url, location.href).pathname.split('/').pop()!
    if (path === 'connections') return Promise.resolve(Response.json([{
      storeId: store, connectionId: 'sample', status: 'ACTIVE', adapterKind: 'ODOO_SANDBOX',
      sourceSystem: 'sample', updatedAt: '2026-12-24T10:00:00Z',
    }]))
    // Keep the response controllable even after abort, to exercise late delivery.
    return new Promise<Response>(resolve => {
      reads.push({ path, signal: init.signal!, reply: status => resolve(Response.json([], { status })) })
    })
  })
  app = createApp(() => [h(AccessSettingsPanel), h(AiRuntimePanel), h(ConnectorPanel)])
  app.mount(document.body)
})

afterEach(async () => {
  app?.unmount()
  reads.forEach(r => r.reply(200))
  await settle()
  clearFormalSession()
  vi.unstubAllGlobals()
  document.body.replaceChildren()
})

async function query(panel: typeof panels[number]) {
  panel.fields.forEach((field, index) => {
    const input = document.querySelector<HTMLInputElement>(`[name="${field}"]`)!
    input.value = index ? target : store
    input.dispatchEvent(new Event('input'))
  })
  await nextTick()
  if (panel.button === '查看信封与冲突') {
    click('查询连接器')
    await settle()
  }
  const start = reads.length
  click(panel.button)
  const pair = reads.slice(start)
  expect(pair.map(r => r.path)).toEqual(panel.paths)
  return pair
}

for (const panel of panels) {
  it.each(panel.paths)(`${panel.button}，%s 先失败时收回同组读取，重试结果不受旧响应影响`, async failed => {
    const pair = await query(panel)
    const slow = pair.find(r => r.path !== failed)!
    pair.find(r => r.path === failed)!.reply(500)
    await settle()
    expect(document.body.textContent).toContain('HTTP 500')
    expect(slow.signal.aborted).toBe(true)
    click(panel.button)
    const retry = reads.slice(2)
    expect(retry.map(r => r.path)).toEqual(panel.paths)
    retry.forEach(r => r.reply(200))
    await settle()
    slow.reply(401)
    await settle()
    expect(formalSession.value).not.toBeNull()
    expect(document.body.textContent).toContain(panel.done)
    expect(document.body.textContent).not.toContain('HTTP 500')
    expect(retry.every(r => !r.signal.aborted)).toBe(true)
  })
}

it('失败只中止本组，卸载中止其他面板和重试组剩余的读取', async () => {
  const access = await query(panels[0])
  const ai = await query(panels[1])
  const connector = await query(panels[2])
  access[0]!.reply(500)
  await settle()
  click(panels[0].button)
  expect([...ai, ...connector].every(r => !r.signal.aborted)).toBe(true)
  expect(reads).toHaveLength(8)
  app!.unmount()
  app = undefined
  expect(reads.slice(1).every(r => r.signal.aborted)).toBe(true)
})

it('活动查询收到 401 清除会话，跨面板中止在途读取', async () => {
  await query(panels[0])
  await query(panels[1])
  const connector = await query(panels[2])
  connector[1]!.reply(401)
  await settle()
  expect(formalSession.value).toBeNull()
  expect(reads.slice(0, -1).every(r => r.signal.aborted)).toBe(true)
  expect(document.body.textContent).toContain('会话已失效')
})
