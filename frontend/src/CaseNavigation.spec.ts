import { createApp } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import App from './App.vue'

const desk = '/api/demo/desk'
const jp = '/api/demo/cases'
const us = jp + '/us'
const corrections = jp + '/corrections'
const link = (id: string) => '#/cases/' + id + '?panel=contacts&from=inbox'
const settle = () => new Promise(resolve => setTimeout(resolve, 0))
let app: ReturnType<typeof createApp>

function click(label: string) {
  const button = [...document.querySelectorAll('button')].find(b => b.textContent.trim() === label)!
  expect(button.disabled).toBe(false)
  button.click()
}

async function navigate(hash: string) {
  history.pushState(null, '', hash)
  window.dispatchEvent(new HashChangeEvent('hashchange'))
  await settle()
}

async function open(hash: string) {
  const scope = { merchant: '合成商家', actor: 'cs', tasks: [], hasUsCases: true, hasCaseInbox: true }
  const japan = {
    queue: { counts: { messages: 3 }, items: [], canSync: true }, staff: {}, needsStaff: false,
  }
  let release!: (response: Response) => void
  const pending = new Promise<Response>(resolve => { release = resolve })
  let writeAborted = false
  const api = vi.fn(async (path: string, init: RequestInit) => {
    if (init.method === 'POST') {
      const response = await pending
      writeAborted = !!init.signal?.aborted
      return response
    }
    if (path === desk) return Response.json(scope)
    if (path === jp) return Response.json(japan)
    if (path === corrections) return Response.json({
      corrections: [], cases: [], candidates: [], feedbackRate: { observedOrders: 0 },
    })
    if (path === us) return Response.json({ canSync: true, rows: [{
      item: { id: 'one', ticket: 'T1', order: 'O1', due: '2026-12-24T14:00Z' },
      line: 'O1-1', excerpt: '合成原单', history: [], reopened: 0,
    }] })
    throw new Error('Unexpected request ' + path)
  })
  vi.stubGlobal('fetch', api)
  sessionStorage.setItem('workbench.collaboration', 'local-test-session')
  history.replaceState(null, '', '/?demo=1' + hash)
  app = createApp(App)
  app.mount(document.body)
  await settle()
  api.mockClear()
  return {
    scope,
    calls: () => api.mock.calls.map(([path, init]) => [init.method, path, init.method === 'POST' ? writeAborted : init.signal?.aborted]),
    async complete(status = 200) {
      release(Response.json(hash === link('us') ? { saved: true } : japan, { status }))
      await settle()
    },
  }
}

afterEach(() => {
  app.unmount()
  document.body.replaceChildren()
  sessionStorage.clear()
  history.replaceState(null, '', '/')
  vi.unstubAllGlobals()
})

const get = (path: string) => ['GET', path, false]
const queue = (destination: string) => destination === 'us' ? [get(us)] : [get(jp), get(corrections)]
const post = (path: string) => ['POST', path + '/sync', false]

it.each(['us', 'japan'])('从待办进入 %s 时先完成工作台复核', async destination => {
  const { calls, scope } = await open('#/inbox')
  scope.merchant = '复核后商家'
  await navigate(link(destination))
  expect(calls()).toEqual([get(desk), ...queue(destination)])
  expect(document.querySelector('.merchant')?.textContent).toContain(scope.merchant)
})

it.each([
  ['us', 'us'], ['us', 'japan'], ['japan', 'us'], ['japan', 'japan'],
] as const)('同步 %s 时经待办进入 %s，写一次，只回读最终去向', async (source, destination) => {
  const { calls, complete } = await open(link(source))
  click(source === 'us' ? '同步美店来信' : '同步获准来信')
  await navigate('#/inbox')
  await navigate(link(destination))
  const write = post(source === 'us' ? us : jp)
  expect(calls()).toEqual([write])
  await complete()
  expect(document.body.textContent).toContain(destination === 'us' ? 'O1-1' : '从日店客服台同步来信后查看')
  expect(calls()).toEqual([write, get(desk), ...queue(destination)])
})

it.each([200, 409])('美店同步中切单，收到 %i 后只按最新工单回读一次', async status => {
  const { calls, complete } = await open(link('us'))
  click('同步美店来信')
  await settle()
  await navigate(link('us/one'))
  await complete(status)
  expect(calls()).toEqual([post(us), get(desk), get(us)])
  expect(document.querySelector('.excerpt')?.textContent).toContain('合成原单')
  if (status === 409) expect(document.body.textContent).toContain('同步遇到来源冲突')
})

it('美店同步中两次回焦，成功后只复核一次，撤权后不再读旧队列', async () => {
  const { calls, complete, scope } = await open(link('us'))
  click('同步美店来信')
  window.dispatchEvent(new Event('focus'))
  window.dispatchEvent(new Event('focus'))
  scope.hasUsCases = false
  await complete()
  expect(calls()).toEqual([post(us), get(desk)])
  expect(document.body.textContent).not.toContain('O1-1')
  expect(document.querySelector('.us-cases')).toBeNull()
})

it('导航后退出丢弃待复核和迟到的同步结果', async () => {
  const { calls, complete } = await open(link('us'))
  click('同步美店来信')
  await navigate(link('japan'))
  click('退出')
  await complete()
  expect(calls()).toEqual([['POST', us + '/sync', true]])
  expect(document.querySelector('input[type="password"]')).toBeTruthy()
})

it('留在美店正常同步只回读本店', async () => {
  const { calls, complete } = await open(link('us'))
  click('同步美店来信')
  await complete()
  expect(calls()).toEqual([post(us), get(us)])
  expect(document.body.textContent).toContain('O1-1')
})
