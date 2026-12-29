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
  let version = '旧'
  const item = (store: string) => ({
    id: 'one', ticket: store + version + '工单', order: 'O1', due: '2026-12-24T14:00Z', messages: 1,
  })
  const japan = () => ({
    queue: { counts: { messages: 1 }, items: [item('日店')], canSync: true }, staff: {}, needsStaff: false,
  })
  const held = new Map<string, Promise<void>>()
  function hold(path: string) {
    let resume!: () => void
    held.set(path, new Promise<void>(resolve => { resume = resolve }))
    return async () => {
      resume()
      await settle()
    }
  }

  function read(path: string) {
    if (path === desk) return scope
    if (path === jp) return japan()
    if (path === corrections) return {
      corrections: [], cases: [], candidates: [], feedbackRate: { observedOrders: 0 },
    }
    if (path === us) return { canSync: true, rows: [{
      item: item('美店'), line: 'O1-1', excerpt: version + '原文', history: [], reopened: 0,
    }] }
    if (path === jp + '/one') return {
      item: item('日店'), source: '合成', zone: 'Asia/Tokyo', line: 'J1', lineCount: 1, version: 1, assignment: 1,
      mail: [{ message: 'm', revision: 1, excerpt: version + '原文', received: '2026-12-24T14:00Z' }],
      policies: [], advice: { next: '核对', publicText: '', basis: 'B', citations: [] },
      history: [], handoffs: [], missingAtHandoff: {},
    }
    throw new Error('Unexpected request ' + path)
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
    // Snapshot on issue, and deliver even if the transport has since been cancelled.
    const response = Response.json(read(path))
    const wait = held.get(path)
    if (wait) {
      held.delete(path)
      await wait
    }
    return response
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
    hold,
    refocus(destination: string, keep: boolean) {
      scope.merchant = '复核后商家'
      if (destination === us) scope.hasUsCases = keep
      else scope.hasCaseInbox = keep
      version = '复核后'
      window.dispatchEvent(new Event('focus'))
      if (keep) window.dispatchEvent(new Event('focus'))
    },
    calls: () => api.mock.calls.map(([path, init]) => [init.method, path, init.method === 'POST' ? writeAborted : init.signal?.aborted]),
    async complete(status = 200) {
      version = '写后'
      release(Response.json(hash === link('us') ? { saved: true } : japan(), { status }))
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
  expect(document.body.textContent).toContain(source === 'us' ? '美店旧工单' : '日店旧工单')
  click(source === 'us' ? '同步美店来信' : '同步获准来信')
  await navigate('#/inbox')
  await navigate(link(destination))
  const write = post(source === 'us' ? us : jp)
  expect(calls()).toEqual([write])
  await complete()
  expect(document.body.textContent).toContain(destination === 'us' ? '美店写后工单' : '日店写后工单')
  expect(document.body.textContent).not.toContain('旧工单')
  expect(calls()).toEqual([write, get(desk), ...queue(destination)])
})

it.each([200, 409])('美店同步中切单，收到 %i 后只按最新工单回读一次', async status => {
  const { calls, complete } = await open(link('us'))
  click('同步美店来信')
  await settle()
  await navigate(link('us/one'))
  await complete(status)
  expect(calls()).toEqual([post(us), get(desk), get(us)])
  expect(document.querySelector('.excerpt')?.textContent).toContain('写后原文')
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
  expect(document.body.textContent).toContain('美店写后工单')
})

for (const keep of [true, false]) {
  const permission = keep ? '仍有权限' : '撤权'
  it.each([
    ['japan', 'us/one'], ['us', 'us/one'], ['us', 'us'], ['us', 'japan'],
  ] as const)(`%s 同步后 %s 队列未回时回焦，${permission}，迟到的旧队列无效`, async (source, target) => {
    const { calls, complete, hold, refocus } = await open(link(source))
    const inPlace = source === target
    const dest = target === 'japan' ? jp : us
    const late = hold(dest)
    click(source === 'us' ? '同步美店来信' : '同步获准来信')
    if (source !== target.split('/')[0]) await navigate('#/inbox')
    if (!inPlace) await navigate(link(target))
    await complete()
    const before = [post(source === 'us' ? us : jp), ...(inPlace ? [] : [get(desk)])]
    expect(calls()).toEqual([...before, get(dest)])

    const checked = hold(desk)
    refocus(dest, keep)
    const during = [...before, ['GET', dest, true], get(desk)]
    await settle()
    expect(calls()).toEqual(during)
    if (!keep) {
      await late()
      expect(document.body.textContent).not.toContain('写后工单')
      expect(document.body.textContent).not.toContain('写后原文')
    }
    await checked()
    if (keep) await late()
    expect(calls()).toEqual([...during, ...(keep ? queue(dest === us ? 'us' : 'japan') : [])])
    expect(document.querySelector('.merchant')?.textContent).toContain('复核后商家')
    expect(document.body.textContent).not.toContain('写后工单')
    expect(document.body.textContent).not.toContain('旧工单')
    if (keep) {
      expect(document.body.textContent).toContain(dest === us ? '美店复核后工单' : '日店复核后工单')
      if (target === 'us/one') expect(document.querySelector('.excerpt')?.textContent).toContain('复核后原文')
    } else {
      expect(document.querySelector('.case-desk')).toBeNull()
    }
  })

  it(`日店原地同步后仅纠正看板未回时回焦，${permission}`, async () => {
    const { calls, complete, hold, refocus } = await open(link('japan'))
    const late = hold(corrections)
    click('同步获准来信')
    await complete()
    expect(calls()).toEqual([post(jp), get(corrections)])
    refocus(jp, keep)
    await settle()
    await late()
    expect(calls()).toEqual([
      post(jp), ['GET', corrections, true], get(desk), ...(keep ? queue('japan') : []),
    ])
    if (keep) expect(document.body.textContent).toContain('日店复核后工单')
    else expect(document.querySelector('.case-desk')).toBeNull()
  })

  it(`日店同步后详情和纠正并读时回焦，${permission}，同组旧读都失效`, async () => {
    const { calls, complete, hold, refocus } = await open(link('japan'))
    const detail = jp + '/one'
    const oldDetail = hold(detail)
    const oldBoard = hold(corrections)
    click('同步获准来信')
    await navigate(link('one'))
    await complete()
    expect(calls()).toEqual([post(jp), get(desk), get(jp), get(detail), get(corrections)])
    refocus(jp, keep)
    await settle()
    await oldDetail()
    await oldBoard()
    expect(calls()).toEqual([
      post(jp), get(desk), get(jp), ['GET', detail, true], ['GET', corrections, true], get(desk),
      ...(keep ? [get(jp), get(detail), get(corrections)] : []),
    ])
    expect(document.body.textContent).not.toContain('写后原文')
    if (keep) expect(document.body.textContent).toContain('复核后原文')
    else expect(document.querySelector('.case-desk')).toBeNull()
  })
}
