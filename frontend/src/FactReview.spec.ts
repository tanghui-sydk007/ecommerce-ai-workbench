import { createApp, nextTick } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import App from './App.vue'
import type { Desk, Ticket } from './features/collaboration/useDesk'
import { visibleTasks } from './features/desk/preview'
import { examples, type Batch, type Ledger, type Row } from './features/facts/imports'

const api = vi.fn<typeof fetch>()
const ticket: Ticket = {
  ...visibleTasks('op', 'us')[0]!, owner: 'op', revision: 1, evidenceRevision: 2,
  canClaim: false, canReadMaterials: true, recipient: 'cs', history: [],
  generation: { version: 0, draft: '', adoptedRunId: null, runs: [] },
}
const material: Row = {
  id: 'first', batchId: 'batch-1', line: 2, raw: 'manual-1,CABLE-01,B,B1,厚度,3.5,cm,商品,厚度上限',
  recordKey: 'manual-1', sku: 'CABLE-01', variant: 'B', lot: 'B1', attribute: 'thickness',
  rawValue: '3.5', unit: 'cm', level: 'product', qualifiers: '厚度上限',
  normalizedValue: '≤35', normalizedUnit: 'mm', error: null, warning: null, outcome: 'VALID',
  sourceVersion: 1, evidenceRevision: 1, previousId: null, duplicateOf: null, conflict: true, active: true, current: true,
}
const batch: Batch = {
  id: material.batchId, fileName: '商品资料.csv', format: 'CSV', at: '2026-04-01T02:00:00Z', version: 1,
  rows: [
    material,
    { ...material, id: 'other', line: 3, raw: 'supplier-1,CABLE-01,B,B1,厚度,36,mm,商品,厚度上限',
      recordKey: 'supplier-1', rawValue: '36', unit: 'mm', normalizedValue: '≤36' },
    { ...material, id: 'copy', line: 4, outcome: 'DUPLICATE', duplicateOf: material.id,
      conflict: false, active: false, current: false },
    { ...material, id: 'unmatched', line: 5, raw: 'item,,,B1,厚度,3.5,cm,商品,"高,低"',
      recordKey: 'item', sku: null, variant: null, qualifiers: '高,低', outcome: 'UNMATCHED', conflict: false, active: false },
    { ...material, id: 'failed', line: 6, raw: 'bad', outcome: 'FAILED', error: '列数错误', conflict: false, active: false },
  ],
}
const ledger: Ledger = { version: 1, batches: [batch], candidates: batch.rows.filter(row => row.active) }
const empty: Ledger = { version: 0, batches: [], candidates: [] }
const desk = (tasks = [ticket]) => Response.json({ merchant: '合成商家', actor: 'op', tasks } satisfies Desk)
const find = <T extends HTMLElement = HTMLElement>(selector: string) => document.querySelector<T>(selector)!
const button = (label: string) => [...document.querySelectorAll('button')].find(b => b.textContent.trim() === label)
const click = (label: string) => button(label)!.click()
const settle = () => new Promise(resolve => setTimeout(resolve, 0))
const payload = () => JSON.parse(String(api.mock.lastCall![1]?.body))
let app: ReturnType<typeof createApp>

beforeEach(() => {
  vi.stubGlobal('fetch', api)
  history.replaceState(null, '', '/?demo=1#/goods/US-103?panel=imports')
  sessionStorage.setItem('workbench.collaboration', 'synthetic-session')
  app = createApp(App)
})

async function mount(state = ledger) {
  api.mockResolvedValueOnce(desk()).mockResolvedValueOnce(Response.json(state))
  app.mount(document.body)
  await settle()
}

afterEach(() => {
  app.unmount()
  document.body.replaceChildren()
  sessionStorage.clear()
  history.replaceState(null, '', '/')
  api.mockReset()
  vi.unstubAllGlobals()
})

it('纯预览不读取导入记录，旧链接也不能打开资料表单', async () => {
  history.replaceState(null, '', '/#/goods/US-103?panel=imports')
  app.mount(document.body)
  await settle()
  expect(find('article').textContent).toContain(ticket.title)
  expect(find('.imports-link, .facts')).toBeNull()
  expect(api).not.toHaveBeenCalled()
})

it('确认前不发资料，连续确认只提交一次，按行核对精确值、冲突和重复来源', async () => {
  await mount(empty)
  click('填入样例')
  await nextTick()
  expect(api).toHaveBeenCalledTimes(2)
  expect(find<HTMLTextAreaElement>('textarea').value).toBe(examples.CSV)
  api.mockResolvedValueOnce(Response.json(ledger))
  click('确认导入')
  click('确认导入')
  await settle()
  expect(api).toHaveBeenCalledTimes(3)
  expect(api).toHaveBeenLastCalledWith('/api/demo/tasks/US-103/imports', expect.objectContaining({
    method: 'POST', credentials: 'omit', redirect: 'error',
    headers: { Authorization: 'Bearer synthetic-session', 'Content-Type': 'application/json' },
  }))
  expect(payload()).toEqual({
    requestId: expect.any(String), version: 0, format: 'CSV', fileName: '商品资料.csv', content: examples.CSV, retryOf: null,
  })
  expect(find('.reading pre').textContent).toBe(material.raw)
  expect(find('.reading').textContent).toContain('冲突待核')
  expect(find('.values').textContent).toContain('≤35 mm')
  find('.related button').click()
  await nextTick()
  expect(find('.values').textContent).toContain('≤36 mm')
  click('重复 1')
  await nextTick()
  expect(button('更正此行')).toBeUndefined()
  click('查看重复来源')
  await nextTick()
  expect(find('.lines [aria-current=true]').dataset.line).toBe('2')
  click('失败 1')
  await nextTick()
  expect(find('.reading').textContent).toContain('列数错误')
  expect(button('补交此行')).toBeDefined()
  click('当前候选 2')
  await nextTick()
  expect(document.querySelectorAll('.lines button')).toHaveLength(2)
})

it('选择文件先本地回显 UTF-8 文本，错误文件禁止提交', async () => {
  await mount(empty)
  const input = find<HTMLInputElement>('input[type=file]')
  const file = (name: string) => {
    Object.defineProperty(input, 'files', { configurable: true, value: [new File([examples.TEXT], name)] })
    input.dispatchEvent(new Event('change'))
  }
  file('拒收.pdf')
  await nextTick()
  expect(button('确认导入')!.disabled).toBe(true)
  file('说明.txt')
  await vi.waitFor(() => expect(find<HTMLTextAreaElement>('textarea').value).toBe(examples.TEXT))
  expect(api).toHaveBeenCalledTimes(2)
  api.mockResolvedValueOnce(Response.json(ledger))
  click('确认导入')
  await settle()
  expect(payload()).toMatchObject({ format: 'TEXT', fileName: '说明.txt', content: examples.TEXT })
})

it('补匹配采用已有映射、保留限定条件，修订后按批次回看旧行', async () => {
  await mount()
  click('待匹配 1')
  await nextTick()
  click('补匹配')
  await nextTick()
  const mapping = find<HTMLSelectElement>('.manual select')
  mapping.value = 'L-US'
  mapping.dispatchEvent(new Event('change'))
  await nextTick()
  const correction = { ...material, id: 'fixed', batchId: 'batch-2', previousId: 'unmatched', sourceVersion: 2 }
  const old = { ...batch, rows: batch.rows.map(row => row.id === 'unmatched' ? { ...row, current: false } : row) }
  api.mockResolvedValueOnce(Response.json({
    version: 2, batches: [{ ...batch, id: 'batch-2', version: 2, rows: [correction] }, old],
    candidates: [correction, ...ledger.candidates],
  } satisfies Ledger))
  click('确认补交')
  await settle()
  expect(payload()).toMatchObject({
    format: 'MANUAL', version: 1, retryOf: 'unmatched',
    content: 'record,mapping,lot,attribute,value,unit,level,qualifiers\nitem,L-US,B1,thickness,3.5,cm,product,"高,低"',
  })
  expect(find('.proof').textContent).toContain('来源 v2')
  click('查看上一修订')
  await nextTick()
  expect(find<HTMLSelectElement>('select[aria-label=导入批次]').value).toBe(batch.id)
  expect(find('.lines [aria-current=true]').dataset.line).toBe('5')
  expect(button('补匹配')).toBeUndefined()
})

it('资料并发变更后刷新列表，旧内容必须核对后才能再次提交', async () => {
  await mount(empty)
  click('填入样例')
  await nextTick()
  api.mockResolvedValueOnce(new Response(null, { status: 409 }))
    .mockResolvedValueOnce(desk()).mockResolvedValueOnce(Response.json(ledger))
  click('确认导入')
  await settle()
  expect(api.mock.calls.map(call => call[1]?.method)).toEqual(['GET', 'GET', 'POST', 'GET', 'GET'])
  expect(find('.facts [role=alert]').textContent).toContain('核对最新批次')
  expect(button('确认导入')!.disabled).toBe(true)
  click('取消')
  await nextTick()
  expect(find('.proof pre').textContent).toBe(material.raw)
})

it('交接后清除编辑内容且只能阅读，失权后原文和资料入口均消失', async () => {
  await mount()
  click('导入资料')
  await nextTick()
  click('填入样例')
  await nextTick()
  api.mockResolvedValueOnce(desk([{ ...ticket, owner: 'cs' }])).mockResolvedValueOnce(Response.json(ledger))
  click('刷新')
  await settle()
  expect(find('textarea, .options .primary')).toBeNull()
  expect(button('导入资料')).toBeUndefined()
  expect(find('.facts').textContent).toContain('仅供查看')
  api.mockResolvedValueOnce(desk([]))
  click('刷新')
  await settle()
  expect(find('.facts, .imports-link')).toBeNull()
  expect(document.body.textContent).not.toContain(material.raw)
  expect(document.body.textContent).toContain('请联系管理员补充授权')
})

it('退出后忽略仍在途的资料响应，口令和原文均不残留', async () => {
  let resolve!: (value: Response) => void
  api.mockResolvedValueOnce(desk()).mockReturnValueOnce(new Promise(done => { resolve = done }))
  app.mount(document.body)
  await settle()
  expect(api).toHaveBeenCalledTimes(2)
  click('退出')
  resolve(Response.json(ledger))
  await settle()
  expect(sessionStorage.length).toBe(0)
  expect(find('.facts')).toBeNull()
  expect(document.body.textContent).not.toContain(material.raw)
})

it('未确定的属性和计量层级在补匹配时保留，不在浏览器猜测', async () => {
  const note = { ...batch.rows[3]!, attribute: 'note', level: '', rawValue: '或许有两款', unit: '', qualifiers: '' }
  await mount({ version: 1, candidates: [], batches: [{ ...batch, rows: [note] }] })
  click('补匹配')
  await nextTick()
  const [mapping, attribute, level] = document.querySelectorAll<HTMLSelectElement>('.manual select')
  expect(attribute!.value).toBe('note')
  expect(attribute!.selectedOptions[0]!.text).toBe('原文待核')
  expect(level!.value).toBe('')
  mapping!.value = 'L-US'
  mapping!.dispatchEvent(new Event('change'))
  await nextTick()
  api.mockResolvedValueOnce(Response.json(ledger))
  click('确认补交')
  await settle()
  expect(payload().content).toContain('\nitem,L-US,B1,note,或许有两款,,,')
})
