import { createApp, nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import App from './App.vue'
import type { Desk, Ticket } from './features/collaboration/useDesk'
import { visibleTasks } from './features/desk/preview'
import { timeline, type Row } from './features/facts/imports'
import { stamp, validPeriod, type Decision, type ReviewState, type SupplyWindow } from './features/facts/review'

const api = vi.fn<typeof fetch>()
const find = <T extends HTMLElement = HTMLElement>(selector: string) => document.querySelector<T>(selector)!
const button = (label: string) => [...document.querySelectorAll('button')].find(b => b.textContent.trim() === label)!
const click = (label: string) => button(label).click()
const settle = () => new Promise(resolve => setTimeout(resolve, 0))
const payload = () => JSON.parse(String(api.mock.lastCall![1]?.body))
const ticket: Ticket = {
  ...visibleTasks('op', 'us')[0]!, owner: 'op', revision: 1, evidenceRevision: 1,
  canClaim: false, canReadMaterials: true, recipient: 'cs', history: [], generation: { version: 0, draft: '', adoptedRunId: null, runs: [] },
}
const desk = (tasks = [ticket]) => Response.json({ actor: 'op', tasks, merchant: '合成商家' } satisfies Desk)
const early = '2026-12-20T09:05:30+08:00'
const switchAt = '2026-12-20T09:06:00+08:00'
const start = '2026-12-20T09:05:00+08:00'
const before = '2026-12-20T08:00:00+08:00'
const row: Row = {
  id: 'r1', actorId: 'op-id', batchId: 'b', line: 2, raw: timeline.split('\n')[1]!,
  sku: 'CABLE-01', variant: 'B', lot: 'LOT-1', attribute: 'thickness', recordKey: 'guide1',
  unit: 'mm', level: 'product', rawValue: '15–35', qualifiers: '含两端', normalizedValue: '[15,35]', normalizedUnit: 'mm',
  warning: '', error: '', outcome: 'VALID', sourceVersion: 1, evidenceRevision: 2, previousId: null,
  duplicateOf: null, conflict: false, active: true, current: true,
}
const rows = [row, { ...row, id: 'r2', lot: 'LOT-2', recordKey: 'guide2', raw: timeline.split('\n')[2]!,
  line: 3, rawValue: '15–32', normalizedValue: '[15,32]', evidenceRevision: 4 }]
const old: Decision = {
  id: 'd1', action: 'APPROVE', rowId: 'r1', lot: 'LOT-1', mapping: 'L-US',
  purposes: ['CONTENT', 'ANSWER'], from: before, until: null, at: '2026-12-20T00:00:01Z',
  grants: [{ from: before, until: null, purpose: 'ANSWER' }], part: 'FULL', predecessorId: null, version: 1,
  actorId: 'cs-id', reason: '核对旧版', value: '[15,35]', unit: 'mm', sourceVersion: 1,
  level: 'product', attribute: 'thickness', evidenceRevision: 2,
}
const current: Decision = {
  ...old, id: 'd2', rowId: 'r2', version: 2, from: start, reason: '核对新版', lot: 'LOT-2', value: '[15,32]',
  grants: [{ from: start, until: null, purpose: 'ANSWER' }],
}
const supply: SupplyWindow = {
  id: 'w1', evidenceId: 'r1', actorId: 'op-id', version: 1, from: before, until: null, at: old.at,
  mapping: 'L-US', lots: ['LOT-1'], active: true, reason: '原供货',
}
function state(): ReviewState {
  return {
    mapping: 'L-US', actorId: 'op-id', staff: { 'op-id': '林夏', 'cs-id': '陈默' },
    listings: ['L-US', 'L-JP'].map(mapping => ({ mapping, sku: 'CABLE-01', variant: 'B', market: mapping.slice(2) })),
    proofs: [{ id: 'label1', lot: 'LOT-1', mapping: 'L-US', label: '实物标签 · LOT-1' }],
    imports: { version: 1, candidates: rows, batches: [{ id: 'b', version: 1, fileName: '换批样例.csv', format: 'CSV', at: old.at, rows }] },
    reviews: { version: 1, decisions: [old] }, supply: { version: 1, windows: [supply], history: [supply] },
  }
}

let app: ReturnType<typeof createApp>
beforeEach(() => {
  history.replaceState(null, '', '/?demo=1#/goods/US-103?panel=review')
  vi.stubGlobal('fetch', api)
  sessionStorage.setItem('workbench.collaboration', 'synthetic-session')
  app = createApp(App)
})
afterEach(() => {
  app.unmount()
  document.body.replaceChildren()
  sessionStorage.clear()
  history.replaceState(null, '', '/')
  api.mockReset()
  vi.unstubAllGlobals()
})
async function mount(data = state(), task = ticket) {
  api.mockResolvedValueOnce(desk([task])).mockResolvedValueOnce(Response.json(data))
  app.mount(document.body)
  await settle()
}
async function fill(selector: string, value: string) {
  const input = find<HTMLInputElement>(selector)
  input.value = value
  input.dispatchEvent(new Event(input.tagName === 'SELECT' ? 'change' : 'input'))
  await nextTick()
}

it.each(['denied', 'removed', 'allowed'])('同店第二条文案引用返回 %s 时，已展开的详情服从最新授权', async mode => {
  const records = state()
  records.reviews.decisions = [old, current]
  await mount(records)
  const traces = () => [...document.querySelectorAll('button')].filter(b => b.textContent === '查看文案引用')
  const copy = { assignmentRevision: ticket.revision, mapping: 'L-US', listings: records.listings, deliveries: [], draft: null }
  api.mockResolvedValueOnce(Response.json(copy))
  traces()[0]!.click()
  await settle()
  expect(document.body.textContent).toContain('已核对当前保存稿')
  api.mockResolvedValueOnce(mode === 'denied' ? new Response(null, { status: 403 }) :
    Response.json({ ...copy, listings: mode === 'removed' ? records.listings.slice(1) : records.listings }))
  traces()[1]!.click()
  await settle()
  expect(sessionStorage.getItem('workbench.collaboration')).toBe('synthetic-session')
  if (mode === 'allowed') {
    expect(document.body.textContent!.match(/已核对当前保存稿/g)).toHaveLength(2)
    expect(document.body.textContent).toContain('原供货')
  } else {
    expect(document.body.textContent).not.toContain('已核对当前保存稿')
    expect(document.body.textContent).not.toContain('原供货')
    expect(document.body.textContent).not.toContain('核对旧版')
    expect(find('.fact-review [role=alert]')).toBeTruthy()
  }
})

it('审定重新核对期间不沿用旧供货、决定和引用，确实失权后保持登录', async () => {
  await mount()
  let release!: (value: Response) => void
  api.mockImplementationOnce(() => new Promise<Response>(ok => { release = ok }))
    .mockResolvedValueOnce(new Response(null, { status: 403 }))
  window.dispatchEvent(new Event('focus'))
  await nextTick()
  expect(find('.records')).toBeNull()
  release(desk())
  await settle()
  expect(find('.records')).toBeNull()
  expect(find('.fact-review [role=alert]')).toBeTruthy()
  expect(sessionStorage.getItem('workbench.collaboration')).toBe('synthetic-session')
})

it('区分本地时间和偏移，按实际时刻检查顺序', () => {
  expect(stamp('2026-12-20T09:06', '+08:00')).toBe(switchAt)
  expect(stamp('2026-12-20T09:05:30', '+08:00')).toBe(early)
  expect(stamp('2026-12-20T09:05:30', '+25:05')).toBe('')
  expect(validPeriod(early, switchAt)).toBe(true)
  expect(validPeriod(early, '2026-12-20T10:05:30+09:00')).toBe(false)
})

it('审批前显示来源和已知供货，确认只发一次且不改变供货', async () => {
  await mount()
  expect(find('.records').textContent).toContain('原供货')
  await fill('[aria-label=候选行]', 'r2')
  expect(find('pre').textContent).toBe(rows[1]!.raw)
  expect(button('确认决定').disabled).toBe(true)
  await fill('textarea', '核对新版')
  api.mockResolvedValueOnce(Response.json({ ...state(), reviews: { version: 2, decisions: [current, old] } }))
  click('确认决定')
  click('确认决定')
  await settle()
  expect(api).toHaveBeenCalledTimes(3)
  expect(api.mock.lastCall![0]).toBe('/api/demo/tasks/US-103/decisions')
  expect(payload()).toEqual({ requestId: expect.any(String), version: 1, importVersion: 1, mapping: 'L-US', rowId: 'r2',
    action: 'APPROVE', lot: 'LOT-2', part: 'FULL', purposes: ['CONTENT', 'ANSWER'], from: start, until: null,
    reason: '核对新版', predecessorId: null })
  expect(find('.records').textContent).toContain('核对新版')
  expect(find('.records').textContent).toContain('原供货')
})

it('原冲突提交人需转交，换人后只读，回看核准人和受控的上游标记', async () => {
  const data = state()
  data.imports.candidates = [{ ...row, conflict: true }]
  data.reviews.decisions = [{ ...old, authorityId: 'trusted', selfReview: true },
    { ...current, authorityId: 'trusted-2', selfReview: false }]
  await mount(data)
  await fill('textarea', '供应商写已审核')
  expect(button('确认决定').disabled).toBe(true)
  expect(find('form').textContent).toContain('转交')
  api.mockResolvedValueOnce(desk([{ ...ticket, owner: 'cs' }])).mockResolvedValueOnce(Response.json(data))
  click('刷新')
  await settle()
  expect(find('form')).toBeNull()
  click('变更记录')
  await nextTick()
  for (const text of ['陈默', '核对旧版', '授权自审', '沿用可信上游']) {
    expect(find('.review-history').textContent).toContain(text)
  }
  api.mockResolvedValueOnce(desk([]))
  click('刷新')
  await settle()
  expect(find('.fact-review')).toBeNull()
  expect(document.body.textContent).not.toContain(row.raw)
})

it('混发保存独立凭据，日期补回整秒并保留输入偏移', async () => {
  await mount()
  click('供货范围')
  await nextTick()
  find('input[value=LOT-2]').click()
  await nextTick()
  expect(find<HTMLSelectElement>('[aria-label=供货依据]').value).toBe('r2')
  find('input[value=LOT-1]').click()
  await fill('[aria-label=生效起点]', '2026-12-20T10:06')
  await fill('[aria-label=生效起点偏移]', '+09:00')
  await fill('textarea', '已核混发')
  api.mockResolvedValueOnce(Response.json(state()))
  click('确认供货')
  await settle()
  expect(api.mock.lastCall![0]).toBe('/api/demo/tasks/US-103/supply')
  expect(payload()).toEqual({ requestId: expect.any(String), version: 1, mapping: 'L-US', lots: ['LOT-2', 'LOT-1'],
    from: '2026-12-20T10:06:00+09:00', until: null, reason: '已核混发', evidenceId: 'r2' })
})

it('试查保留旧批与新批对比，实物查询不自报批次，切店后清空结果', async () => {
  await mount({ ...state(), reviews: { version: 2, decisions: [current, old] } })
  click('依据试查')
  await nextTick()
  const answer = { mapping: 'L-US', attribute: 'thickness', purpose: 'ANSWER', at: early, use: 'CURRENT',
    proofId: null, lots: ['LOT-1'], window: supply, pending: '', decisions: [old], supplyVersion: 1 }
  api.mockResolvedValueOnce(Response.json(answer))
  click('查询依据')
  await settle()
  expect(payload().at).toBe(early)
  expect(find('.lookup-result').textContent).toContain('LOT-2 已批准')
  click('09:06:00')
  await nextTick()
  api.mockResolvedValueOnce(Response.json({ ...answer, at: switchAt, decisions: [current], lots: ['LOT-2'] }))
  click('查询依据')
  await settle()
  expect(payload().at).toBe(switchAt)
  expect(find('.lookup-result').textContent).toContain('[15,32]')
  expect(find('.lookup-previous').textContent).toContain('[15,35]')
  await fill('[aria-label=查询情形]', 'OWNED')
  await fill('[aria-label=实物证明]', 'label1')
  api.mockResolvedValueOnce(Response.json({ ...answer, use: 'OWNED', proofId: 'label1', window: null }))
  click('查询依据')
  await settle()
  expect(payload()).toEqual({ mapping: 'L-US', attribute: 'thickness', purpose: 'ANSWER', at: switchAt,
    use: 'OWNED', proofId: 'label1' })
  api.mockResolvedValueOnce(Response.json(state()))
    .mockResolvedValueOnce(Response.json({ ...state(), mapping: 'L-JP' }))
  await fill('[aria-label=店铺映射]', 'L-JP')
  await settle()
  expect(api.mock.calls.slice(-2).map(([path]) => path)).toEqual([
    '/api/demo/tasks/US-103/review', '/api/demo/tasks/US-103/review?mapping=L-JP',
  ])
  expect(find<HTMLSelectElement>('[aria-label=店铺映射]').value).toBe('L-JP')
  expect(find('.lookup-result')).toBeNull()
  expect(find<HTMLSelectElement>('[aria-label=查询情形]').value).toBe('OWNED')
  expect(find<HTMLSelectElement>('[aria-label=实物证明]').value).toBe('')
})

it('同网址跨历史只收到 popstate 时按原条目重新核权，证明被替换后须先确认', async () => {
  await mount()
  click('依据试查')
  await nextTick()
  await fill('[aria-label=查询情形]', 'OWNED')
  await fill('[aria-label=实物证明]', 'label1')
  click('09:06:00')
  await nextTick()
  const first = history.state
  const url = location.href
  history.pushState(null, '', '#/goods/US-103')
  api.mockResolvedValueOnce(desk())
  window.dispatchEvent(new HashChangeEvent('hashchange'))
  await settle()
  history.pushState(null, '', url)
  api.mockResolvedValueOnce(desk()).mockResolvedValueOnce(Response.json(state()))
  window.dispatchEvent(new HashChangeEvent('hashchange'))
  await settle()
  expect(history.state).not.toEqual(first)
  click('依据试查')
  await nextTick()
  expect(find<HTMLSelectElement>('[aria-label=查询情形]').value).toBe('CURRENT')

  const updated = state()
  updated.proofs[0]!.id = 'replacement'
  api.mockClear().mockResolvedValueOnce(desk()).mockResolvedValueOnce(Response.json(updated))
  history.replaceState(first, '', url)
  window.dispatchEvent(new PopStateEvent('popstate', { state: first }))
  await settle()
  expect(api.mock.calls.map(([path]) => path)).toEqual(['/api/demo/desk', '/api/demo/tasks/US-103/review'])
  expect(find<HTMLSelectElement>('[aria-label=查询情形]').value).toBe('OWNED')
  expect(find<HTMLInputElement>('[aria-label=查询时间]').value).toBe('2026-12-20T09:06')
  expect(find<HTMLSelectElement>('[aria-label=实物证明]').value).toBe('')
  await fill('[aria-label=实物证明]', 'replacement')
  expect(button('查询依据').disabled).toBe(true)
  click('确认查询条件')
  await nextTick()
  expect(button('查询依据').disabled).toBe(false)
  expect(api).toHaveBeenCalledTimes(2)
})

it('整页重载后不从历史记录取回证明或时刻，先确认再使用新条件', async () => {
  await mount()
  click('依据试查')
  await nextTick()
  await fill('[aria-label=查询情形]', 'OWNED')
  await fill('[aria-label=实物证明]', 'label1')
  click('09:06:00')
  await nextTick()
  expect(history.state).toEqual({ reviewEntry: expect.any(String) })
  expect(location.hash).toBe('#/goods/US-103?panel=review')
  app.unmount()
  app = createApp(App)
  await mount()
  click('依据试查')
  await nextTick()
  expect(button('查询依据').disabled).toBe(true)
  expect(find('.caution').textContent).toContain('上次试查条件已失效')
  click('确认查询条件')
  await nextTick()
  expect(button('查询依据').disabled).toBe(false)
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
})

it.each(['回焦', '刷新'])('%s 后直接重查不改变查询时刻、偏移、属性或用途', async action => {
  await mount()
  click('依据试查')
  await nextTick()
  await fill('[aria-label=查询属性]', 'quantity')
  await fill('[aria-label=查询用途]', 'CONTENT')
  await fill('[aria-label=查询时间]', '2026-12-20T10:06')
  await fill('[aria-label=查询时间偏移]', '+09:00')
  const input = { mapping: 'L-US', use: 'CURRENT', at: '2026-12-20T10:06:00+09:00',
    attribute: 'quantity', purpose: 'CONTENT', proofId: null }
  const reply = { ...input, decisions: [], lots: [], pending: '待核' }
  api.mockResolvedValueOnce(Response.json(reply))
  click('查询依据')
  await settle()
  expect(payload()).toEqual(input)
  api.mockResolvedValueOnce(desk()).mockResolvedValueOnce(Response.json(state()))
  if (action === '刷新') click('刷新')
  else window.dispatchEvent(new Event('focus'))
  await settle()
  expect(find('.lookup-result')).toBeNull()
  api.mockResolvedValueOnce(Response.json(reply))
  click('查询依据')
  await settle()
  expect(payload()).toEqual(input)
})

it.each([true, false])('回焦后保持已售实物，只保留当前店仍可核对的原证明（仍有效 %s）', async valid => {
  await mount()
  click('依据试查')
  await nextTick()
  await fill('[aria-label=查询情形]', 'OWNED')
  await fill('[aria-label=实物证明]', 'label1')
  const fresh = state()
  if (!valid) fresh.proofs[0]!.id = 'different'
  api.mockResolvedValueOnce(desk()).mockResolvedValueOnce(Response.json(fresh))
  window.dispatchEvent(new Event('focus'))
  await settle()
  expect(find<HTMLSelectElement>('[aria-label=查询情形]').value).toBe('OWNED')
  expect(find<HTMLSelectElement>('[aria-label=实物证明]').value).toBe(valid ? 'label1' : '')
  expect(find('.lookup-result')).toBeNull()
  click('09:06:00')
  await nextTick()
  if (!valid) {
    expect(button('查询依据').disabled).toBe(true)
    const count = api.mock.calls.length
    find('.fact-review form').dispatchEvent(new Event('submit', { cancelable: true }))
    await settle()
    expect(api).toHaveBeenCalledTimes(count)
    click('确认查询条件')
    await nextTick()
    expect(api).toHaveBeenCalledTimes(count)
  }
  expect(button('查询依据').disabled).toBe(false)
  api.mockResolvedValueOnce(Response.json({ mapping: 'L-US', use: 'OWNED', at: switchAt, attribute: 'thickness',
    purpose: 'ANSWER', proofId: valid ? 'label1' : null, lots: valid ? ['LOT-1'] : [], decisions: valid ? [old] : [],
    pending: valid ? '' : '待核' }))
  click('查询依据')
  await settle()
  expect(payload()).toMatchObject({ mapping: 'L-US', use: 'OWNED', at: switchAt, proofId: valid ? 'label1' : null })
})

it('交接再领后按手选店铺重读，不能把入口店铺的同名证明带过来', async () => {
  history.replaceState(null, '', '/?demo=1#/goods/US-103?panel=review&mapping=L-US&use=OWNED')
  await mount()
  const japan = { ...state(), mapping: 'L-JP', proofs: [{ ...state().proofs[0]!, id: 'jp', mapping: 'L-JP' }] }
  api.mockResolvedValueOnce(Response.json(state())).mockResolvedValueOnce(Response.json(japan))
  await fill('[aria-label=店铺映射]', 'L-JP')
  await settle()
  expect(find<HTMLSelectElement>('[aria-label=店铺映射]').value).toBe('L-JP')
  await fill('[aria-label=实物证明]', 'jp')
  api.mockResolvedValueOnce(desk([{ ...ticket, revision: ticket.revision + 3 }]))
    .mockResolvedValueOnce(Response.json(state())).mockResolvedValueOnce(Response.json(japan))
  click('刷新')
  await settle()
  expect(api.mock.lastCall![0]).toBe('/api/demo/tasks/US-103/review?mapping=L-JP')
  expect(find<HTMLSelectElement>('[aria-label=店铺映射]').value).toBe('L-JP')
  expect(find<HTMLSelectElement>('[aria-label=查询情形]').value).toBe('OWNED')
  expect(find<HTMLSelectElement>('[aria-label=实物证明]').value).toBe('jp')
})

it('追溯纠错绑定原决定和旧批，另一个批次仅提供修订证据', async () => {
  await mount()
  await fill('[aria-label=候选行]', 'r2')
  await fill('[aria-label=决定类型]', 'CORRECT')
  expect(button('确认决定').disabled).toBe(true)
  await fill('[aria-label=关联决定]', 'd1')
  await fill('[aria-label=审批范围]', 'MAX')
  await fill('textarea', '追溯纠正旧批上限')
  expect(find('.effect').textContent).toContain('LOT-1')
  expect(find('.source pre').textContent).toContain('LOT-2')
  api.mockResolvedValueOnce(Response.json(state()))
  click('确认决定')
  await settle()
  expect(payload()).toMatchObject({ action: 'CORRECT', rowId: 'r2', predecessorId: 'd1', lot: 'LOT-1',
    purposes: ['ANSWER'], part: 'MAX', from: before })
})

it('撤销保留原来源和用途，不接受空时段；并发变更后刷新不重放旧决定', async () => {
  await mount()
  await fill('[aria-label=候选行]', 'r2')
  await fill('[aria-label=决定类型]', 'REVOKE')
  await fill('[aria-label=关联决定]', 'd1')
  await fill('textarea', '停止依赖此依据')
  await fill('[aria-label=结束时间]', '2026-12-20T08:00')
  expect(button('确认决定').disabled).toBe(true)
  await fill('[aria-label=结束时间]', '2026-12-20T09:00')
  api.mockResolvedValueOnce(new Response(null, { status: 409 }))
    .mockResolvedValueOnce(desk())
    .mockResolvedValueOnce(Response.json({ ...state(), reviews: { version: 2, decisions: [current, old] } }))
  click('确认决定')
  await settle()
  expect(JSON.parse(String(api.mock.calls[2]![1]!.body))).toMatchObject({ action: 'REVOKE', rowId: 'r1',
    predecessorId: 'd1', lot: 'LOT-1', until: '2026-12-20T09:00:00+08:00' })
  expect(api.mock.calls.map(c => c[1]?.method)).toEqual(['GET', 'GET', 'POST', 'GET', 'GET'])
  expect(button('确认决定').disabled).toBe(true)
  expect(find('.records').textContent).toContain('核对新版')
})
