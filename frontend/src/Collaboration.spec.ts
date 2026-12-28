import { createApp, nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import App from './App.vue'
import type { Desk, Ticket } from './features/collaboration/useDesk'
import { visibleTasks } from './features/desk/preview'

const code = 'local-test-session'
const api = vi.fn<typeof fetch>()
const at = '2026-01-01T05:00:00Z'
const candidate = {
  id: 'run-1', evidenceRevision: 3, draftVersion: 0, template: 'test-v1', status: 'READY' as const,
  candidate: '核对新批次', evidence: '说明书第 2 页', unresolved: '待确认', nextStep: '核对原文',
  calls: 1, cost: 1, createdAt: at,
}
let task: Ticket
let app: ReturnType<typeof createApp>
const find = <T extends HTMLElement = HTMLElement>(selector: string) => document.querySelector<T>(selector)!
const button = (label: string) => [...document.querySelectorAll('button')].find(b => b.textContent.trim() === label)
const click = (label: string) => button(label)!.click()
const body = () => JSON.parse(String(api.mock.lastCall![1]?.body))
const response = (tasks = [task], actor: Desk['actor'] = 'op') =>
  Response.json({ merchant: '合成商家', actor, tasks } satisfies Desk)
const settle = () => new Promise(resolve => setTimeout(resolve, 0))

function mount() {
  app = createApp(App)
  app.mount(document.body)
}

async function login() {
  mount()
  api.mockResolvedValueOnce(response())
  const input = find<HTMLInputElement>('input[type="password"]')
  input.value = code
  input.dispatchEvent(new Event('input'))
  await nextTick()
  click('进入工作台')
  await settle()
}

async function edit(text: string) {
  const input = find<HTMLTextAreaElement>('textarea')
  input.value = text
  input.dispatchEvent(new Event('input'))
  await nextTick()
}

beforeEach(() => {
  history.replaceState(null, '', '/?demo=1#/inbox')
  vi.stubGlobal('fetch', api)
  // jsdom exposes dialog markup but not the browser's modal lifecycle.
  Object.assign(HTMLDialogElement.prototype, {
    showModal(this: HTMLDialogElement) { this.open = true },
    close(this: HTMLDialogElement) { this.open = false },
  })
  task = {
    ...visibleTasks('op', 'us')[0]!, owner: 'op', revision: 2, evidenceRevision: 3,
    canClaim: false, canReadMaterials: true, editableShops: ['L-US', 'L-JP'], recipient: 'cs', due: '01月02日 08:00',
    history: [{ revision: 2, actor: 'op', owner: 'op', operation: 'CLAIM', reason: 'HANDOFF', at }],
    generation: { version: 0, draft: '', adoptedRunId: null, runs: [] },
  }
})

afterEach(() => {
  app.unmount()
  document.body.replaceChildren()
  sessionStorage.clear()
  history.replaceState(null, '', '/')
  api.mockReset()
  vi.unstubAllGlobals()
})

it('口令只随授权头发送，刷新回读，退出后在途响应不能恢复记录', async () => {
  await login()
  expect(api).toHaveBeenCalledWith('/api/demo/desk', expect.objectContaining({
    credentials: 'omit', cache: 'no-store', headers: { Authorization: 'Bearer ' + code },
  }))
  expect(document.body.textContent).toContain('合成商家')
  expect(find('select[aria-label="切换演示身份"]')).toBeNull()
  click('复制链接')
  await settle()
  const link = find<HTMLInputElement>('input[readonly]').value
  expect(link).toBe(location.origin + '/?demo=1#/goods/US-103')
  app.unmount()
  api.mockResolvedValueOnce(response())
  mount()
  await settle()
  expect(find('article').textContent).toContain(task.title)
  let resolve!: (value: Response) => void
  api.mockReturnValueOnce(new Promise(done => { resolve = done }))
  click('刷新')
  click('退出')
  resolve(response())
  await settle()
  expect(find('article')).toBeNull()
  expect(sessionStorage.length).toBe(0)
})

it('转交必须确认，重复点击只提交一次，接手前只读且不提供办理入口', async () => {
  await login()
  click('转交')
  await nextTick()
  expect(find('dialog[open]').textContent).toContain('陈默')
  expect(api).toHaveBeenCalledTimes(1)
  api.mockResolvedValueOnce(response([{ ...task, revision: 3, owner: 'cs', recipient: null }]))
  click('确认转交')
  click('确认转交')
  await settle()
  expect(api).toHaveBeenCalledTimes(2)
  expect(api.mock.lastCall![0]).toBe('/api/demo/tasks/US-103/transfer')
  expect(body()).toEqual({ requestId: expect.any(String), revision: 2, reason: 'HANDOFF' })
  expect(find('.byline').textContent).toContain('陈默')
  expect(button('转交')).toBeUndefined()
  expect(find('textarea')).toBeNull()
})

it('文案复核人只看到获权入口，从审定旧链接返回事项后仍能进入稿件', async () => {
  task = { ...task, owner: 'cs', canReadMaterials: false }
  history.replaceState(null, '', '/?demo=1#/goods/US-103?panel=review')
  await login()
  expect(api).toHaveBeenCalledTimes(1)
  expect(find('.imports-link')).toBeNull()
  const links = document.querySelectorAll<HTMLAnchorElement>('.product-links a')
  expect(links).toHaveLength(1)
  const toContent = links[0]!.hash
  expect(toContent).toContain('panel=content')
  api.mockResolvedValueOnce(response()).mockResolvedValueOnce(Response.json({
    assignmentRevision: task.revision, mapping: 'L-JP', editableShops: [], version: 1, draftVersion: 1, runs: [], deliveries: [], confirmed: false,
    requiresReview: true, canConfirm: true, generationBlock: '当前身份仅可复核本站稿件。',
    draft: { title: '日本語', feature: '', spec: '', condition: '' },
    listings: [{ mapping: 'L-JP', sku: 'CABLE-01', variant: 'B' }],
    report: { ruleVersion: 'test', blocked: false, lines: [] },
  }))
  history.replaceState(null, '', toContent)
  window.dispatchEvent(new HashChangeEvent('hashchange'))
  await settle()
  expect(button('复核此版')).toBeDefined()
  expect(find('.content-desk a[href*="panel=review"]')).toBeNull()
  expect(button('保存并校验')).toBeUndefined()
  expect(api.mock.calls.map(([path]) => path)).toEqual([
    '/api/demo/desk', '/api/demo/desk', '/api/demo/tasks/US-103/copies',
  ])
})


const goodsContent = '#/goods/US-103?panel=content'
const copyTitle = () => find<HTMLTextAreaElement>('[aria-label=标题]').value
const editorShop = () => find<HTMLSelectElement>('[aria-label=文案店铺]')

async function navigate(hash: string) {
  history.replaceState(null, '', hash)
  window.dispatchEvent(new HashChangeEvent('hashchange'))
  await settle()
}

async function chooseShop(mapping: string) {
  editorShop().value = mapping
  editorShop().dispatchEvent(new Event('change'))
  await settle()
}

function mockCopyApi(desk: () => Response = response) {
  const scope = { japan: true, editableShops: ['L-US', 'L-JP'], expireJapanOnRead: false, expired: false, denied: [] as string[], stale: false }
  api.mockImplementation(async path => {
    const url = new URL(String(path), location.href)
    if (scope.expired) return new Response(null, { status: 401 })
    if (url.pathname.endsWith('/desk')) return desk()
    const listings = (scope.japan ? ['US', 'JP'] : ['US'])
      .map(market => ({ mapping: 'L-' + market, sku: 'CABLE-01', variant: 'B', market }))
    const mapping = url.searchParams.get('mapping') ?? 'L-US'
    const shops = listings.map(listing => ({ listing, supply: null, draftVersion: 1, rows: [] }))
    if (url.pathname.endsWith('/cutover')) return Response.json({ checkedAt: at, shops })
    if (url.pathname.endsWith('/questions')) return Response.json({ listings, proofs: [] })
    if (mapping === 'L-JP' && scope.expireJapanOnRead) scope.japan = false
    const citation = url.pathname.includes('/display/observations/')
    if ((mapping === 'L-JP' && !scope.japan) || (citation && scope.stale)) {
      scope.denied.push(url.pathname)
      return new Response(null, { status: 403 })
    }
    if (citation) return Response.json({ reference: url.pathname.split('/').pop(), listing: { mapping },
      location: { kind: 'FIELD', slot: 'spec' }, value: '35 mm', current: 'MATCH', version: 1 })
    if (url.pathname.endsWith('/display')) return Response.json({ mapping, coverage: shops, items: [] })
    if (url.pathname.endsWith('/review')) return Response.json({ mapping, listings, imports: { candidates: [] },
      proofs: [], reviews: { decisions: [] }, supply: { windows: [] } })
    return Response.json({ assignmentRevision: task.revision, mapping, listings, editableShops: scope.editableShops, version: 1, draftVersion: 1, runs: [], deliveries: [],
      draft: { title: mapping + ' 已保存', feature: '', spec: '', condition: '' } })
  })
  return scope
}

async function withEdits() {
  const scope = mockCopyApi()
  history.replaceState(null, '', '/?demo=1' + goodsContent)
  sessionStorage.setItem('workbench.collaboration', code)
  mount()
  await settle()
  await edit('美店手改')
  await chooseShop('L-JP')
  await edit('日店手改')
  return scope
}

async function openJapanCopy() {
  const desk: Desk = { merchant: '合成商家', actor: 'op', tasks: [task],
    productMappings: ['L-US', 'L-JP'], hasCaseInbox: true, hasUsCases: true }
  mockCopyApi(() => Response.json(desk))
  history.replaceState(null, '', '/?demo=1#/inbox?mine=1')
  sessionStorage.setItem('workbench.collaboration', code)
  sessionStorage.setItem('collaboration.market', 'jp')
  mount()
  await settle()
  await navigate(find<HTMLAnchorElement>('a[href*="panel=content"][href*="mapping=L-JP"]').hash)
  expect(editorShop().value).toBe('L-JP')
  return desk
}

it.each(['审定与供货', '查旧单', '核对本站稿'])('日店文案跨店进入美店%s，返回原稿且保留两个店的手改和首页筛选', async entry => {
  await openJapanCopy()
  await edit('日店手改')
  await chooseShop('L-US')
  await edit('美店手改')
  await chooseShop('L-JP')
  click('换批清单')
  await settle()
  const card = '[data-shop="L-US"]'
  if (entry === '核对本站稿') {
    find<HTMLButtonElement>(card + ' button').click()
    await settle()
    expect(editorShop().value).toBe('L-US')
  }
  const source = entry === '核对本站稿' ? '.content-desk header' : card
  const mode = entry === '查旧单' ? 'use=OWNED' : 'history=1'
  await navigate(find<HTMLAnchorElement>(source + ' a[href*="' + mode + '"]').hash)
  expect(find<HTMLSelectElement>('[aria-label=店铺映射]')?.value).toBe('L-US')
  if (entry === '查旧单') expect(find<HTMLSelectElement>('[aria-label=查询情形]').value).toBe('OWNED')
  else expect(button('变更记录')?.getAttribute('aria-pressed')).toBe('true')
  await navigate(find<HTMLAnchorElement>('.fact-review header a').hash)
  expect(editorShop().value).toBe(entry === '核对本站稿' ? 'L-US' : 'L-JP')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
  await chooseShop('L-JP')
  expect(copyTitle()).toBe('日店手改')
  await navigate(find<HTMLAnchorElement>('.content-desk header a').hash)
  expect(location.hash).toBe('#/inbox?mine=1')
  expect(find<HTMLSelectElement>('[aria-label=店铺范围]').value).toBe('jp')
  expect(find('a.task, a[href*="/cases/us"]')).toBeNull()
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
  expect(JSON.stringify([sessionStorage, localStorage])).not.toContain('手改')
})

it.each(['重新指派', '只收回美店编辑权'])('日店文案跨店后%s，返回仅保留仍有效的手改', async mode => {
  await openJapanCopy()
  await edit('日店手改')
  await chooseShop('L-US')
  await edit('美店手改')
  await navigate(find<HTMLAnchorElement>('.content-desk header a[href*="history=1"]').hash)
  expect(find<HTMLSelectElement>('[aria-label=店铺映射]')?.value).toBe('L-US')
  if (mode === '重新指派') task.revision++
  else {
    task.editableShops = ['L-JP']
    click('刷新')
    await settle()
    task.editableShops = ['L-JP', 'L-US']
  }
  await navigate(find<HTMLAnchorElement>('.fact-review header a').hash)
  expect(editorShop().value).toBe('L-US')
  expect(copyTitle()).toBe('L-US 已保存')
  await chooseShop('L-JP')
  expect(copyTitle()).toBe(mode === '重新指派' ? 'L-JP 已保存' : '日店手改')
})

it('日店文案跨店入口只适用于同时可见的两店，普通美店事项和审定链接仍按首页筛选', async () => {
  const desk = await openJapanCopy()
  click('换批清单')
  await settle()
  const link = find<HTMLAnchorElement>('[data-shop="L-US"] a[href*="use=OWNED"]').hash
  api.mockClear()
  await navigate('#/goods/US-103?from=inbox&panel=review&mapping=L-US&history=1')
  expect(find('.fact-review')).toBeNull()
  await navigate('#/goods/US-103?from=inbox')
  expect(find('article')).toBeNull()
  desk.productMappings = ['L-JP']
  await navigate(link)
  expect(find('.fact-review')).toBeNull()
  expect(find<HTMLSelectElement>('[aria-label=店铺范围]').value).toBe('jp')
  expect(api.mock.calls.every(([path]) => path === '/api/demo/desk')).toBe(true)
})

it.each(['leave', 'focus', 'stay', 'allowed'])('保存美店时日店目录变化，按实际回包清稿一次 %s', async mode => {
  await withEdits()
  await chooseShop('L-US')
  let release!: (value: Response) => void
  api.mockImplementationOnce(() => new Promise<Response>(ok => { release = ok }))
  click('保存并校验')
  await settle()
  expect(body()).toMatchObject({ operation: 'SAVE', mapping: 'L-US' })
  if (mode === 'focus') window.dispatchEvent(new Event('focus'))
  else if (mode !== 'stay') await navigate('#/goods/US-103')
  // Both shops are already readable on the next GET. Only the saved snapshot witnessed the loss.
  const listings = (mode === 'allowed' ? ['L-US', 'L-JP'] : ['L-US']).map(mapping => ({ mapping }))
  release(Response.json({ assignmentRevision: task.revision, mapping: 'L-US', listings, editableShops: ['L-US', 'L-JP'], version: 2, draftVersion: 2, runs: [], deliveries: [],
    draft: { title: '美店手改', feature: '', spec: '', condition: '' } }))
  await settle()
  await navigate(goodsContent)
  await chooseShop('L-JP')
  expect(copyTitle()).toBe(mode === 'allowed' ? '日店手改' : 'L-JP 已保存')
  expect(api.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(1)
})

async function reviewer(materials: boolean, reverse = false) {
  task = { ...task, owner: 'cs', canReadMaterials: materials }
  const scope = { shops: reverse ? ['L-JP', 'L-US'] : ['L-US', 'L-JP'] }
  api.mockImplementation(async (path, init) => {
    const url = new URL(String(path), location.href)
    if (url.pathname.endsWith('/desk')) return response()
    const mapping = init?.body ? body().mapping : url.searchParams.get('mapping') ?? scope.shops[0]
    const version = mapping === 'L-US' ? 7 : 11
    return Response.json({ assignmentRevision: task.revision, mapping, version, draftVersion: version, editableShops: [], listings: scope.shops.map(mapping => ({ mapping })),
      draft: { title: mapping + ' 已保存', feature: '', spec: '', condition: '' },
      report: { blocked: false, lines: [] }, runs: [], deliveries: [], requiresReview: true, canConfirm: true,
      confirmed: !!init?.body })
  })
  history.replaceState(null, '', '/?demo=1' + goodsContent)
  sessionStorage.setItem('workbench.collaboration', code)
  mount()
  await settle()
  await chooseShop(scope.shops[1]!)
  expect(find<HTMLTextAreaElement>('[aria-label=标题]').readOnly).toBe(true)
  return scope
}

it.each(['换批清单', '页面与素材核验'])('%s 资料拒读后按文案目录恢复复核店铺，撤店时不再请求原稿', async panel => {
  const scope = await reviewer(true)
  api.mockResolvedValueOnce(new Response(null, { status: 403 }))
  click(panel)
  await settle()
  expect(find('.content-desk [role=alert]')).toBeTruthy()

  task = { ...task, canReadMaterials: false, editableShops: [] }
  const desk = { merchant: '合成商家', actor: 'op', tasks: [task], productMappings: [] } satisfies Desk
  api.mockClear().mockResolvedValueOnce(Response.json(desk))
  click('返回文案与交付')
  await settle()
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  expect(find('.content-desk a[href*="panel=review"]')).toBeNull()
  expect(api.mock.calls.map(([path]) => String(path).split('/').pop())).toEqual([
    'desk', 'copies', 'copies?mapping=L-JP',
  ])

  scope.shops = ['L-US']
  api.mockClear().mockResolvedValueOnce(Response.json(desk))
  click('刷新')
  await settle()
  expect(editorShop().value).toBe('L-US')
  expect(copyTitle()).toBe('L-US 已保存')
  expect(api.mock.calls.map(([path]) => String(path).split('/').pop())).toEqual(['desk', 'copies'])
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
})

it.each(['search', 'refresh', 'focus', 'reverse', 'limited', 'gain', 'lose'])('复核人重新核权仍确认原选店及版本 %s', async mode => {
  await reviewer(mode !== 'limited' && mode !== 'gain', mode === 'reverse')
  if (mode === 'gain' || mode === 'lose') task = { ...task, canReadMaterials: mode === 'gain' }
  const selected = editorShop().value
  if (mode === 'search') window.dispatchEvent(new KeyboardEvent('keydown', { ctrlKey: true, key: 'k' }))
  else if (mode === 'refresh') click('刷新')
  else window.dispatchEvent(new Event('focus'))
  await settle()
  if (mode === 'search') find<HTMLDialogElement>('dialog[open]').close()
  expect(editorShop().value).toBe(selected)
  expect(button('保存并校验')).toBeUndefined()
  click('复核此版')
  expect(find('dialog[open]').textContent).toContain(selected === 'L-US' ? '美国站 · 英语 · v7' : '日本站 · 日语 · v11')
  click('确认此版')
  await settle()
  expect(body()).toMatchObject({ operation: 'CONFIRM', mapping: selected, version: selected === 'L-US' ? 7 : 11 })
  expect(api.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(1)
})

it.each([400, 403, 409])('保存后先离页，明确拒绝只失效本店的编辑，冲突和输入错误留稿 %i', async status => {
  await withEdits()
  let finish!: (value: Response) => void
  api.mockImplementationOnce(() => new Promise<Response>(resolve => { finish = resolve }))
  click('保存并校验')
  await navigate('#/goods/US-103')
  finish(new Response(null, { status }))
  await settle()
  await navigate(goodsContent)
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe(status === 403 ? 'L-JP 已保存' : '日店手改')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
  expect(api.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(1)
})

it('仅撤编辑时仍选原店并显示只读保存稿，重新获权不恢复旧手改', async () => {
  const scope = await withEdits()
  scope.editableShops = ['L-US']
  click('刷新')
  await settle()
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  expect(find<HTMLTextAreaElement>('[aria-label=标题]').readOnly).toBe(true)
  expect(button('保存并校验')).toBeUndefined()
  scope.editableShops.push('L-JP')
  click('刷新')
  await settle()
  expect(copyTitle()).toBe('L-JP 已保存')
  expect(button('保存并校验')).toBeDefined()
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
})

it('在商品资料页核实日店只读，返回文案前已恢复编辑权，仍只保留美店手改', async () => {
  await withEdits()
  await navigate('#/goods/US-103')
  task = { ...task, editableShops: ['L-US'] }
  click('刷新')
  await settle()
  task = { ...task, editableShops: ['L-US', 'L-JP'] }
  await navigate(goodsContent)
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
})

it('复核弹窗中原店失权，原确认失效，绝不带到另一店', async () => {
  const scope = await reviewer(true)
  click('复核此版')
  const previous = button('确认此版')!
  scope.shops = ['L-US']
  window.dispatchEvent(new Event('focus'))
  await settle()
  expect(editorShop().value).toBe('L-US')
  expect(find('dialog[open]')).toBeNull()
  previous.click()
  await settle()
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
})

it('搜索中断换批读取时不能当作空目录，关闭后仍在原店并保留两店手稿', async () => {
  await withEdits()
  api.mockImplementationOnce((_, init) => new Promise((_, reject) => {
    init!.signal!.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')))
  }))
  click('换批清单')
  await settle()
  expect(find('.cutover [role=status]')).toBeTruthy()
  const signal = api.mock.lastCall![1]!.signal!
  window.dispatchEvent(new KeyboardEvent('keydown', { ctrlKey: true, key: 'k' }))
  await settle()
  expect(signal.aborted).toBe(true)
  find<HTMLDialogElement>('dialog[open]').close()
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('日店手改')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
})

const citationLink = '#/goods/US-103?panel=observation&mapping=L-JP&observation=00000000-0000-4000-8000-000000000001'

function holdRead(part: string) {
  const send = api.getMockImplementation()!
  let release!: () => void
  const blocked = new Promise<void>(ok => { release = ok })
  let held: AbortSignal | undefined
  api.mockImplementation(async (path, init) => {
    const reply = send(path, init)
    if (!held && String(path).endsWith(part)) {
      held = init!.signal!
      await blocked
    }
    return reply
  })
  return { signal: () => held, release }
}

it('先选日店再打开搜索，请求中断后按刚选的店重查，不沿用上个店铺', async () => {
  await withEdits()
  await chooseShop('L-US')
  const pending = holdRead('copies?mapping=L-JP')
  await chooseShop('L-JP')
  window.dispatchEvent(new KeyboardEvent('keydown', { ctrlKey: true, key: 'k' }))
  await settle()
  expect(pending.signal()?.aborted).toBe(true)
  find<HTMLDialogElement>('dialog[open]').close()
  pending.release()
  await settle()
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('日店手改')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
})

it('显式取消读取未收到店权结论，刷新后可恢复两店编辑，不重发写入', async () => {
  await withEdits()
  api.mockRejectedValueOnce(new DOMException('cancelled', 'AbortError'))
  click('换批清单')
  await settle()
  expect(sessionStorage.getItem('workbench.collaboration')).toBe(code)
  click('刷新')
  await settle()
  expect(copyTitle()).toBe('日店手改')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
})

it('转交进行中两次回焦，等待唯一写入结束后只核权一次', async () => {
  await login()
  click('转交')
  await nextTick()
  let release!: (value: Response) => void
  api.mockImplementationOnce(() => new Promise<Response>(ok => { release = ok }))
    .mockResolvedValueOnce(response([]))
  click('确认转交')
  await nextTick()
  window.dispatchEvent(new Event('focus'))
  window.dispatchEvent(new Event('focus'))
  expect(api).toHaveBeenCalledTimes(2)
  expect(api.mock.lastCall![1]!.signal!.aborted).toBe(false)
  release(response([{ ...task, revision: 3, owner: 'cs' }]))
  await settle()
  expect(api.mock.calls.map(([path, init]) => [path, init?.method])).toEqual([
    ['/api/demo/desk', 'GET'], ['/api/demo/tasks/US-103/transfer', 'POST'], ['/api/demo/desk', 'GET'],
  ])
  expect(document.body.textContent).not.toContain(task.title)
})

it.each(['copies', 'review'])('选店请求 %s 仍在途中时搜索，保留日店，不抢占工作台请求', async panel => {
  await withEdits()
  const selected = holdRead(panel + '?mapping=L-JP')
  if (panel === 'review') await navigate('#/goods/US-103?panel=review&mapping=L-JP')
  else {
    click('换批清单')
    await settle()
    click('返回文案与交付')
    await settle()
  }
  const desk = holdRead('/desk')
  window.dispatchEvent(new KeyboardEvent('keydown', { ctrlKey: true, key: 'k' }))
  await settle()
  expect(selected.signal()?.aborted).toBe(true)
  selected.release()
  await settle()
  desk.release()
  await settle()
  expect(desk.signal()?.aborted).toBe(false)
  find<HTMLDialogElement>('dialog[open]').close()
  if (panel === 'review') {
    expect(find<HTMLSelectElement>('[aria-label=店铺映射]').value).toBe('L-JP')
    await navigate(goodsContent)
  }
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('日店手改')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
})

it.each(['cutover', 'display', 'copies', 'review', 'observation'])('回焦时废弃失权前已发出的 %s 读取，迟到响应不能恢复旧店', async panel => {
  const scope = await withEdits()
  const target = panel === 'observation' ? citationLink.split('=').pop() + '?mapping=L-JP'
    : panel === 'cutover' ? panel : panel + '?mapping=L-JP'
  const pending = holdRead(target)
  if (panel === 'review') await navigate('#/goods/US-103?panel=review&mapping=L-JP')
  else if (panel === 'observation') await navigate(citationLink)
  else {
    click(panel === 'display' ? '页面与素材核验' : '换批清单')
    await settle()
    if (panel === 'copies') {
      click('返回文案与交付')
      await settle()
    }
  }
  expect(pending.signal()).toBeTruthy()
  scope.japan = false
  window.dispatchEvent(new Event('focus'))
  await settle()
  pending.release()
  await settle()
  expect(pending.signal()!.aborted).toBe(true)
  expect(find('[data-shop="L-JP"], [data-testid=observed-value], option[value="L-JP"]')).toBeNull()
  expect(document.body.textContent).not.toContain('日店手改')
  scope.japan = true
  await navigate(goodsContent)
  expect(copyTitle()).toBe('美店手改')
  await chooseShop('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
})

it.each(['focus', 'manual', 'between', 'stale'])('引用核对返回 403，先恢复店权再返回，只清理已失权店铺 %s', async mode => {
  const scope = await withEdits()
  await navigate(citationLink)
  expect(find('[data-testid=observed-value]').textContent).toBe('35 mm')
  scope.stale = mode === 'stale'
  scope.expireJapanOnRead = mode === 'between'
  scope.japan = scope.stale || scope.expireJapanOnRead
  if (mode === 'focus') window.dispatchEvent(new Event('focus'))
  else click('重新核对')
  await settle()
  expect(scope.denied).toHaveLength(1)
  expect(find('[data-testid=observed-value]')).toBeNull()
  expect(find('.citation [role=alert]').textContent).toContain('引用不可用')
  scope.japan = true
  scope.expireJapanOnRead = false
  await navigate(goodsContent)
  expect(sessionStorage.getItem('workbench.collaboration')).toBe(code)
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
  await chooseShop('L-JP')
  expect(copyTitle()).toBe(scope.stale ? '日店手改' : 'L-JP 已保存')
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
})

it.each([true, false])('引用页资料目录被拒后清除原手稿，按文案目录恢复选店（日店仍可见 %s）', async visible => {
  const scope = await withEdits()
  await navigate(citationLink)
  api.mockClear().mockResolvedValueOnce(new Response(null, { status: 403 }))
  click('重新核对')
  await settle()
  expect(api.mock.calls.map(([path]) => path)).toEqual(['/api/demo/tasks/US-103/questions'])
  expect(find('[data-testid=observed-value]')).toBeNull()
  expect(sessionStorage.getItem('workbench.collaboration')).toBe(code)
  api.mockClear()
  click('重新核对')
  await settle()
  expect(api).toHaveBeenCalledTimes(1)
  expect(find('[data-testid=observed-value]').textContent).toBe('35 mm')
  task = { ...task, canReadMaterials: false, editableShops: [] }
  scope.japan = visible
  api.mockClear()
  await navigate(goodsContent)
  expect(editorShop().value).toBe(visible ? 'L-JP' : 'L-US')
  expect(copyTitle()).toBe(visible ? 'L-JP 已保存' : 'L-US 已保存')
  expect(api.mock.calls.map(([path]) => String(path).split('/').pop())).toEqual(
    visible ? ['desk', 'copies', 'copies?mapping=L-JP'] : ['desk', 'copies'])
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
  scope.japan = true
  task = { ...task, canReadMaterials: true, editableShops: scope.editableShops }
  click('刷新')
  await settle()
  await chooseShop('L-US')
  expect(copyTitle()).toBe('L-US 已保存')
  await chooseShop('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
})

it('查看美店实见时日店范围收窄，恢复授权后只保留美店手稿', async () => {
  const scope = await withEdits()
  scope.japan = false
  await navigate('#/goods/US-103?panel=observation&mapping=L-US&observation=00000000-0000-4000-8000-000000000002')
  expect(find('[data-testid=observed-value]').textContent).toBe('35 mm')
  scope.japan = true
  await navigate(goodsContent)
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
  await chooseShop('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  expect(scope.denied).toEqual([])
})

it('清单确实返回空目录时退出编辑范围，店铺重新出现不带回手稿', async () => {
  await withEdits()
  api.mockResolvedValueOnce(Response.json({ checkedAt: at, shops: [] }))
  click('换批清单')
  await settle()
  expect(find('.cutover [role=alert]')).toBeTruthy()
  click('返回文案与交付')
  await settle()
  expect(copyTitle()).toBe('L-US 已保存')
  await chooseShop('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
})

it('查旧单往返只在当前事项内保留分店手改，不写浏览器存储，换人或离开事项后丢弃', async () => {
  await withEdits()
  click('换批清单')
  await settle()
  await navigate(find<HTMLAnchorElement>('[data-shop="L-US"] a[href*="OWNED"]').hash)
  expect(find<HTMLSelectElement>('[aria-label="查询情形"]').value).toBe('OWNED')
  expect(document.body.textContent).not.toContain('日店手改')
  expect(JSON.stringify([localStorage, sessionStorage])).not.toContain('日店手改')
  await navigate(goodsContent)
  expect(copyTitle()).toBe('日店手改')
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
  task = { ...task, owner: 'cs', revision: 3 }
  await navigate(goodsContent)
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('L-US 已保存')
  task = { ...task, owner: 'op', revision: 4 }
  await navigate(goodsContent)
  await edit('美店手改')
  await chooseShop('L-JP')
  await navigate('#/goods')
  await navigate(goodsContent)
  expect(editorShop().value).toBe('L-US')
  expect(copyTitle()).toBe('L-US 已保存')
})

it.each(['换批清单', '页面与素材核验'])('%s 返回前已转交又由原人认领，仍选日店，两店只展示保存稿', async panel => {
  await withEdits()
  click(panel)
  await settle()
  task = { ...task, revision: task.revision + 3 }
  api.mockClear()
  click('返回文案与交付')
  await settle()
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('L-US 已保存')
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
})

it.each(['换批清单', '页面与素材核验'])('%s 内刷新发现经办已换，原身份仍能看日店，只保留选店', async panel => {
  await withEdits()
  click(panel)
  await settle()
  task = { ...task, owner: 'cs', revision: task.revision + 1, editableShops: [] }
  click('刷新')
  await settle()
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  expect(find<HTMLTextAreaElement>('[aria-label=标题]').readOnly).toBe(true)
  task = { ...task, owner: 'op', revision: task.revision + 2, editableShops: ['L-US', 'L-JP'] }
  click('刷新')
  await settle()
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('L-US 已保存')
})

it.each(['换批清单', '页面与素材核验'])('%s 同人重新认领后直接切店，保留新指派手改、丢弃旧指派手改', async panel => {
  await withEdits()
  task = { ...task, revision: task.revision + 3 }
  await chooseShop('L-US')
  await edit('本轮新稿')
  click(panel)
  await settle()
  click('返回文案与交付')
  await settle()
  expect(editorShop().value).toBe('L-US')
  expect(copyTitle()).toBe('本轮新稿')
  await chooseShop('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
})

it('工作台读取后才重新认领，文案读取核对的是新指派，不显示旧稿', async () => {
  await withEdits()
  const previous = holdRead('/desk')
  click('刷新')
  await settle()
  task = { ...task, revision: task.revision + 3 }
  previous.release()
  await settle()
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('L-US 已保存')
})

it('旧窗口直接保存带原指派版本，交接冲突不重投，不带回旧稿', async () => {
  await withEdits()
  const original = task.revision
  task = { ...task, revision: original + 3 }
  api.mockClear().mockResolvedValueOnce(new Response(null, { status: 409 }))
  click('保存并校验')
  await settle()
  const writes = api.mock.calls.filter(([, init]) => init?.method === 'POST')
  expect(writes).toHaveLength(1)
  expect(JSON.parse(String(writes[0]![1]?.body))).toMatchObject({ mapping: 'L-JP', assignmentRevision: original })
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
})

it('返回时先核指派，回焦取到新版本后，迟到的旧指派不能恢复手改', async () => {
  await withEdits()
  click('换批清单')
  await settle()
  const previous = holdRead('/desk')
  click('返回文案与交付')
  await settle()
  expect(find('.composition')).toBeNull()
  expect(editorShop()).toBeNull()
  task = { ...task, revision: task.revision + 3 }
  window.dispatchEvent(new Event('focus'))
  await settle()
  expect(previous.signal()?.aborted).toBe(true)
  previous.release()
  await settle()
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('L-US 已保存')
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
})

it('从日店文案明确核对美店稿，指派未变则切到美店且两店均保留手改', async () => {
  await withEdits()
  click('换批清单')
  await settle()
  find<HTMLButtonElement>('[data-shop=L-US] button').click()
  await settle()
  expect(editorShop().value).toBe('L-US')
  expect(copyTitle()).toBe('美店手改')
  await chooseShop('L-JP')
  expect(copyTitle()).toBe('日店手改')
})

it.each(['换批清单', '页面与素材核验', '查旧单'])('%s 未手动刷新时撤店，先核可见范围再返回，恢复授权不恢复旧编辑', async entry => {
  const scope = await withEdits()
  click(entry === '查旧单' ? '换批清单' : entry)
  await settle()
  if (entry === '查旧单') {
    await navigate(find<HTMLAnchorElement>('[data-shop="L-JP"] a[href*="OWNED"]').hash)
    expect(find<HTMLSelectElement>('[aria-label=店铺映射]').value).toBe('L-JP')
  }
  scope.japan = false
  if (entry === '查旧单') {
    window.dispatchEvent(new Event('focus'))
    await settle()
    expect(find<HTMLSelectElement>('[aria-label=店铺映射]')?.value).toBe('L-US')
    expect(find<HTMLSelectElement>('[aria-label=查询情形]').value).toBe('OWNED')
    await navigate(goodsContent)
  } else {
    click('返回文案与交付')
    await settle()
  }
  expect(scope.denied).toEqual([])
  expect(sessionStorage.getItem('workbench.collaboration')).toBe(code)
  expect(editorShop().value).toBe('L-US')
  expect(copyTitle()).toBe('美店手改')
  scope.japan = true
  click('刷新')
  await settle()
  await chooseShop('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
})

it('读完店铺目录才撤权时，只重查一次当前范围，保留有效登录和另一店手稿', async () => {
  const scope = await withEdits()
  click('换批清单')
  await settle()
  scope.expireJapanOnRead = true
  api.mockClear()
  click('返回文案与交付')
  await settle()
  expect(api.mock.calls.map(([path]) => String(path).split('/').pop())).toEqual([
    'desk', 'copies', 'copies?mapping=L-JP', 'copies',
  ])
  expect(sessionStorage.getItem('workbench.collaboration')).toBe(code)
  expect(editorShop().value).toBe('L-US')
  expect(editorShop().options).toHaveLength(1)
  expect(copyTitle()).toBe('美店手改')
})

it('同事项查看售后引用保留两店手稿和原店，不写稿，真正 401 后即使同人重进也清空', async () => {
  const scope = await withEdits()
  await navigate('#/goods/US-103?panel=observation&mapping=L-JP')
  expect(find('.citation')).toBeTruthy()
  expect(document.body.textContent).not.toContain('手改')
  await navigate('#/goods/US-103')
  await navigate(goodsContent)
  expect(editorShop().value).toBe('L-JP')
  expect(copyTitle()).toBe('日店手改')
  await chooseShop('L-US')
  expect(copyTitle()).toBe('美店手改')
  expect(api.mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true)
  scope.expired = true
  click('刷新')
  await settle()
  expect(sessionStorage.getItem('workbench.collaboration')).toBeNull()
  expect(find('textarea')).toBeNull()
  scope.expired = false
  const input = find<HTMLInputElement>('input[type=password]')
  input.value = code
  input.dispatchEvent(new Event('input'))
  await nextTick()
  click('进入工作台')
  await settle()
  expect(copyTitle()).toBe('L-US 已保存')
  await chooseShop('L-JP')
  expect(copyTitle()).toBe('L-JP 已保存')
})

it.each([403, 409])('文件返回 %i 后只重查原店，拒绝时清空该店，保留登录和获权手稿', async status => {
  const report = { ruleVersion: 'test', blocked: false, lines: [] }
  const file = { id: 'test-file', draftVersion: 1, name: 'JP.txt', at, actorId: 'author',
    affectedFields: [], readers: [], report }
  const page = (mapping: string, available = false) => Response.json({
    assignmentRevision: task.revision, mapping, editableShops: ['L-US', 'L-JP'], version: 3, draftVersion: 1, runs: [], report, savedReport: report, confirmed: true, exportReady: available,
    requiresReview: true, canConfirm: true, generationBlock: '',
    listings: ['L-US', 'L-JP'].map(mapping => ({ mapping, sku: 'CABLE-01', variant: 'B' })),
    draft: { title: mapping + ' 已保存', feature: '', spec: '', condition: '' },
    deliveries: mapping === 'L-JP' ? [{ ...file, available }] : [],
  })
  async function select(mapping: string) {
    api.mockResolvedValueOnce(page(mapping, true))
    const target = find<HTMLSelectElement>('[aria-label="文案店铺"]')
    target.value = mapping
    target.dispatchEvent(new Event('change'))
    await settle()
  }

  history.replaceState(null, '', '/?demo=1#/goods/US-103?panel=content')
  sessionStorage.setItem('workbench.collaboration', code)
  api.mockResolvedValueOnce(response()).mockResolvedValueOnce(page('L-US'))
  mount()
  await settle()
  await edit('美店未保存标题')
  await select('L-JP')
  api.mockResolvedValueOnce(new Response(null, { status })).mockResolvedValueOnce(page('L-JP'))
  click('下载文件')
  await settle()
  expect(api.mock.calls.slice(-2).map(([path]) => path)).toEqual([
    '/api/demo/tasks/US-103/copies/L-JP/files/test-file', '/api/demo/tasks/US-103/copies?mapping=L-JP',
  ])
  expect(find<HTMLTextAreaElement>('textarea').value).toBe('L-JP 已保存')
  expect(button('下载文件')).toBeUndefined()
  expect(button('生成本地文件')).toBeUndefined()
  expect(find('.assessment').textContent).toContain('无本站导出权限')
  await select('L-US')
  expect(find<HTMLTextAreaElement>('textarea').value).toBe('美店未保存标题')
  await select('L-JP')
  api.mockResolvedValueOnce(new Response(null, { status })).mockResolvedValueOnce(new Response(null, { status: 403 }))
  click('下载文件')
  await settle()
  expect(find('textarea, .deliveries')).toBeNull()
  expect(sessionStorage.getItem('workbench.collaboration')).toBe(code)
  api.mockResolvedValueOnce(response()).mockResolvedValueOnce(page('L-US'))
  click('刷新')
  await settle()
  expect(copyTitle()).toBe('美店未保存标题')
})

it('认领遇到冲突只回读，再次失权后移除原文、搜索结果和计数', async () => {
  task = { ...task, canClaim: true, owner: null, recipient: null }
  await login()
  api.mockResolvedValueOnce(new Response(null, { status: 409 }))
    .mockResolvedValueOnce(response([{ ...task, owner: 'cs', canClaim: false }]))
  click('认领')
  await settle()
  expect(api.mock.calls.map(c => c[1]?.method)).toEqual(['GET', 'POST', 'GET'])
  expect(find('.byline').textContent).toContain('陈默')
  expect(button('认领')).toBeUndefined()
  api.mockResolvedValueOnce(response([]))
  click('核对原文')
  await settle()
  expect(find('article, .results a, .counter')).toBeNull()
  expect(document.body.textContent).toContain('补充授权')
  expect(document.body.textContent).not.toContain(task.title)
})

it('固定响应先复核，编辑并确认采纳时记录准确候选和版本', async () => {
  await login()
  task.generation.runs = [candidate]
  api.mockResolvedValueOnce(response())
  click('提取规格')
  await settle()
  expect(body()).toEqual({ requestId: expect.any(String), mode: 'NORMAL', evidenceRevision: 3, version: 0 })
  expect(find<HTMLTextAreaElement>('textarea').value).toBe('')
  click('带入草稿')
  await nextTick()
  expect(find<HTMLTextAreaElement>('textarea').value).toBe(candidate.candidate)
  await edit('核对后保留')
  task.generation = { ...task.generation, draft: '核对后保留', version: 1, adoptedRunId: candidate.id }
  api.mockResolvedValueOnce(response())
  click('确认采纳')
  await settle()
  expect(body()).toEqual({ requestId: expect.any(String), version: 0, draft: '核对后保留', adoptedRunId: candidate.id })
  expect(button('带入草稿')).toBeUndefined()
  expect(button('保存草稿')!.disabled).toBe(true)
})

it('超时不再发起调用，手工保存后迟到结果只能对照，未知费用不计为零', async () => {
  task.generation.runs = [{ ...candidate, status: 'UNKNOWN', candidate: null, cost: null }]
  await login()
  expect(button('提取规格')!.disabled).toBe(true)
  expect(find('.assistant').textContent).toContain('模拟费用 待核实')
  await edit('已人工复核')
  task.generation = { ...task.generation, draft: '已人工复核', version: 1 }
  api.mockResolvedValueOnce(response())
  click('保存草稿')
  await settle()
  expect(body().adoptedRunId).toBeNull()
  task.generation.runs = [{ ...candidate, status: 'LATE' }]
  api.mockResolvedValueOnce(response())
  click('模拟迟到结果')
  await settle()
  expect(body()).toEqual({ runId: candidate.id })
  expect(find<HTMLTextAreaElement>('textarea').value).toBe('已人工复核')
  expect(find('.assistant').textContent).toContain('仅供对比')
  expect(button('带入草稿')).toBeUndefined()
})

it.each(['核对原文', '搜索工作台'])('重新获得焦点发现撤权，关闭%s并清除旧内容', async label => {
  await login()
  api.mockResolvedValueOnce(response())
  if (label === '搜索工作台') find('button[aria-label="搜索工作台"]').click()
  else click(label)
  await settle()
  expect(find('dialog[open]')).toBeTruthy()
  api.mockResolvedValueOnce(response([]))
  window.dispatchEvent(new Event('focus'))
  await settle()
  expect(find('dialog, .counter, article')).toBeNull()
  expect(document.body.textContent).not.toContain('35 mm')
  expect(document.body.textContent).toContain('请联系管理员补充授权')
})

it('模型关闭时允许完全手工保存。提交结果未知则清空工作台且不重发', async () => {
  await login()
  const mode = find<HTMLSelectElement>('select[aria-label="本次运行"]')
  mode.value = 'DISABLED'
  mode.dispatchEvent(new Event('change'))
  task.generation.runs = [{ ...candidate, status: 'DISABLED', candidate: null, calls: 0, cost: 0 }]
  api.mockResolvedValueOnce(response())
  click('提取规格')
  await settle()
  expect(body().mode).toBe('DISABLED')
  expect(find('.assistant').textContent).toContain('模型已关闭')
  await edit('暂缓切换')
  api.mockRejectedValueOnce(new Error())
  click('保存草稿')
  await settle()
  expect(api).toHaveBeenCalledTimes(3)
  expect(find('article')).toBeNull()
  expect(document.body.textContent).toContain('提交结果未知')
})

it('协作选店只用本次授权，保留我负责，撤权后清除入口、旧筛选和计数', async () => {
  await login()
  const view = { merchant: '合成商家', actor: 'op', tasks: [task], hasCaseInbox: true, hasUsCases: true,
    usTotals: { total: 2, ended: 2, closed: 1, reopened: 0 } } satisfies Desk
  api.mockImplementation(async () => Response.json(view))
  click('刷新')
  await settle()
  expect(find('.us-totals').textContent).toContain('已结案 1/2')
  await navigate('#/inbox?mine=1')
  const selector = find<HTMLSelectElement>('[aria-label="店铺范围"]')
  selector.value = 'jp'
  selector.dispatchEvent(new Event('change'))
  await settle()
  expect(location.hash).toBe('#/inbox?mine=1')
  expect(find('.us-totals')).toBeNull()
  expect(find('a.task')).toBeNull()
  expect(find('a[href*="/cases/us"]')).toBeNull()
  expect(find('a[href*="/cases/japan"]')).toBeTruthy()
  api.mockResolvedValueOnce(response())
  click('刷新')
  await settle()
  expect(selector.value).toBe('us')
  expect(selector.disabled).toBe(true)
  expect(sessionStorage.getItem('collaboration.market')).toBeNull()
  expect(find('a[href*="/cases/japan"]')).toBeNull()
  expect(find('a.task')).toBeTruthy()
})

it('没有共享事项也能进入单独授权的客服台，预览偏好不扩大范围', async () => {
  await login()
  sessionStorage.setItem('demo.market', 'jp')
  api.mockResolvedValueOnce(Response.json({ merchant: '合成商家', actor: 'cs', tasks: [], hasUsCases: true }))
  click('刷新')
  await settle()
  expect(find<HTMLSelectElement>('[aria-label="店铺范围"]').value).toBe('us')
  expect(find('a[href*="/cases/us"]')).toBeTruthy()
  expect(find('a[href*="/cases/japan"]')).toBeNull()
  expect(find('a[href*="/goods/"]')).toBeNull()
  click('退出')
  await settle()
  expect(sessionStorage.getItem('demo.market')).toBe('jp')
})
