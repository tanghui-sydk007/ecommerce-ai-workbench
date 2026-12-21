import { createApp, h, nextTick, shallowRef } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Task } from '../desk/model'
import type { Decision } from '../facts/review'
import AnswerDesk from './AnswerDesk.vue'
import type { Directory, Question, Result } from './advice'

const task = shallowRef<Task>({
  id: 'US-103', workspace: 'goods', shop: 'us', owner: 'op', kind: '规格差异',
  title: '核对规格', summary: '', due: '', state: '', next: '', sources: [],
})
const directory: Directory = {
  listings: [
    { mapping: 'L-US', sku: 'CABLE-01', variant: 'B', market: 'US' },
    { mapping: 'L-JP', sku: 'CABLE-01', variant: 'B', market: 'JP' },
    { mapping: 'L-BOX', sku: 'REFILL-01', variant: '盒装', market: 'US' },
    { mapping: 'H-A', sku: 'CABLE-01', variant: 'A', market: 'HISTORY' },
  ],
  proofs: [
    { id: 'proof1', mapping: 'L-US', lot: 'LOT-1', label: '美店旧批标签' },
    { id: 'proof2', mapping: 'L-JP', lot: 'LOT-2', label: '日店旧批标签' },
  ],
}
const at = '2026-12-20T09:05:30+08:00'
const source: Decision = {
  id: 'decision1', mapping: 'L-US', action: 'APPROVE', rowId: 'row1', lot: 'LOT-1', version: 1,
  part: 'FULL', predecessorId: null, sourceVersion: 2, evidenceRevision: 3, actorId: 'op', reason: '仅内部可见',
  purposes: ['ANSWER'], grants: [], from: at, until: null, at, level: 'product', attribute: 'thickness',
  value: '[15,35]', unit: 'mm',
}
function answer(q: Question): Result {
  return {
    reply: { conclusion: 'FIT', text: '厚度在范围内', conditions: ['需核对桌沿'], followUp: '空间是否足够？', excerpts: ['15–35 mm'] },
    internalReply: null, batches: [{ lot: 'LOT-1', conclusion: 'FIT' }],
    basis: { mapping: q.mapping, use: q.use, proofId: q.proofId, at: q.at ?? at, attribute: 'thickness',
      purpose: q.use === 'HISTORY' ? 'INTERNAL' : 'ANSWER', supplyVersion: 1, decisions: [source],
      lots: ['LOT-1'], window: null, pending: '' },
    ruleVersion: 'test-v1',
  }
}
const load = vi.fn<() => Promise<Directory | undefined>>()
const ask = vi.fn<(q: Question) => Promise<Result | undefined>>()
const find = <T extends HTMLElement = HTMLElement>(selector: string) => document.querySelector<T>(selector)!
const settle = () => new Promise(resolve => setTimeout(resolve, 0))
const submit = () => find<HTMLButtonElement>('.primary').click()
async function fill(label: string, value: string) {
  const field = find<HTMLInputElement>('[aria-label="' + label + '"]')
  field.value = value
  field.dispatchEvent(new Event(field.tagName === 'SELECT' ? 'change' : 'input'))
  await nextTick()
}

let app: ReturnType<typeof createApp>
beforeEach(async () => {
  load.mockResolvedValue(directory)
  ask.mockImplementation(async q => answer(q))
  app = createApp(() => h(AnswerDesk, {
    task: task.value, busy: false, returnUrl: '#/goods', reviewUrl: '#/goods/US-103?panel=review', load, ask,
  }))
  app.mount(document.body)
  await settle()
})
afterEach(() => {
  app.unmount()
  document.body.replaceChildren()
  vi.resetAllMocks()
})

it('原文保留精度和单位，点击后先反馈，重复提交和输入变化后的迟到结果均不生效', async () => {
  let resolve!: (value: Result) => void
  ask.mockReturnValueOnce(new Promise(done => { resolve = done }))
  await fill('试问内容', '板厚 35.10 mm でも使えますか？')
  await fill('拟答语言', 'ja-JP')
  submit()
  submit()
  await nextTick()
  expect(ask).toHaveBeenCalledOnce()
  const q = ask.mock.calls[0]![0]
  expect(q).toEqual({ mapping: 'L-US', use: 'CURRENT', at: null, proofId: null,
    locale: 'ja-JP', text: '板厚 35.10 mm でも使えますか？' })
  expect(find('[role=status]').textContent).toContain('正在核对')
  await fill('试问内容', '4 cm')
  resolve(answer(q))
  await settle()
  expect(find('.answer-result')).toBeNull()
})

it('公开预览与内部来源独立，实物证明受店铺限制且移去证明后旧拟答立即失效', async () => {
  await fill('查询情形', 'OWNED')
  expect(find('[aria-label=实物证明]').textContent).not.toContain('日店旧批标签')
  await fill('实物证明', 'proof1')
  submit()
  await settle()
  expect(ask.mock.lastCall![0]).toMatchObject({ use: 'OWNED', proofId: 'proof1' })
  const reply = find('.answer-public').textContent
  for (const text of ['厚度在范围内', '需核对桌沿', '空间是否足够？', '15–35 mm']) expect(reply).toContain(text)
  for (const text of ['美店旧批标签', 'LOT-1', '仅内部可见', 'decision1', 'row1', 'test-v1']) {
    expect(reply).not.toContain(text)
    expect(find('.answer-basis').textContent).toContain(text)
  }
  await fill('实物证明', '')
  expect(find('.answer-result')).toBeNull()
  submit()
  await settle()
  expect(ask.mock.lastCall![0]).toMatchObject({ use: 'OWNED', proofId: null })
  await fill('店铺映射', 'L-JP')
  expect(find('.answer-result')).toBeNull()
  expect(find('[aria-label=实物证明]')).toBeNull()
  await fill('查询情形', 'OWNED')
  expect(find('[aria-label=实物证明]').textContent).not.toContain('美店旧批标签')
})

it('回放必须填写有效时间和偏移，耗材问题直接交后端核算', async () => {
  await fill('店铺映射', 'L-BOX')
  find('[aria-label=指定回放时间]').click()
  await nextTick()
  expect(find<HTMLButtonElement>('.primary').disabled).toBe(true)
  await fill('回放时间', '2026-12-20T09:05:30')
  await fill('回放时间偏移', '+09:00')
  submit()
  await settle()
  expect(ask.mock.lastCall![0]).toMatchObject({ mapping: 'L-BOX', use: 'CURRENT', at: '2026-12-20T09:05:30+09:00', text: '2 盒' })
  expect(find('[role=status]').textContent).toContain('员工回放')
  await fill('回放时间偏移', '+20:00')
  expect(find('.answer-result')).toBeNull()
  expect(find<HTMLButtonElement>('.primary').disabled).toBe(true)
})

it('历史映射禁止公开投射，任务授权刷新后清空旧依据', async () => {
  await fill('店铺映射', 'H-A')
  ask.mockImplementationOnce(async q => ({
    ...answer(q), internalReply: { conclusion: 'ASK', text: '历史款仅供比对', conditions: [], followUp: '', excerpts: [] },
  }))
  submit()
  await settle()
  expect(ask.mock.lastCall![0]).toMatchObject({ mapping: 'H-A', use: 'HISTORY', proofId: null })
  expect(find('.answer-public')).toBeNull()
  expect(document.body.textContent).not.toContain('厚度在范围内')
  expect(find('.answer-basis').textContent).toContain('历史款仅供比对')
  expect(find<HTMLAnchorElement>('.answer-basis a').hash).toBe('#/goods/US-103?panel=review&mapping=H-A&history=1')
  expect(find('.answer-basis').textContent).toContain('仅内部可见')
  load.mockResolvedValueOnce({ listings: [], proofs: [] })
  task.value = { ...task.value }
  await settle()
  expect(document.body.textContent).not.toContain('仅内部可见')
  expect(find('form')).toBeNull()
})

it('混发逐批判断只出现在内部，切换语言与重新查询失败时不保留旧结论', async () => {
  ask.mockImplementationOnce(async q => {
    const response = answer(q)
    response.reply = { conclusion: 'ASK', text: '不同批次厚度要求有差异', conditions: [], followUp: '请核对批次标签。', excerpts: [] }
    response.basis.lots.push('LOT-2')
    response.batches.push({ lot: 'LOT-2', conclusion: 'OUTSIDE' })
    return response
  })
  submit()
  await settle()
  expect(find('.answer-basis').textContent).toContain('LOT-2 · 超出范围')
  expect(find('.answer-public').textContent).not.toContain('LOT-2')
  expect(find('.answer-public').textContent).toContain('请核对批次标签。')
  await fill('拟答语言', 'en-US')
  expect(find('.answer-result')).toBeNull()
  submit()
  await settle()
  expect(find('.answer-text').lang).toBe('en-US')
  ask.mockResolvedValueOnce(undefined)
  submit()
  await settle()
  expect(find('.answer-result')).toBeNull()
  expect(find('[role=status]').textContent).toContain('未取得')
})

it('超长输入保留全文并阻止试问，读取失败不继续显示加载中', async () => {
  const text = '35 mm'.padEnd(500) + '或 4 cm'
  await fill('试问内容', text)
  expect(find<HTMLTextAreaElement>('textarea').value).toBe(text)
  expect(find('[role=alert]').textContent).toContain('500')
  submit()
  expect(ask).not.toHaveBeenCalled()
  load.mockResolvedValueOnce(undefined)
  task.value = { ...task.value }
  await settle()
  expect(find('[role=status]').textContent).toContain('未能读取商品')
})
