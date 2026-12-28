import { createApp, h, nextTick, shallowRef } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Decision } from '../facts/review'
import { copy, type Line, type State } from './content'
import CopyTrace from './CopyTrace.vue'

const at = '2026-12-20T09:05:30+08:00'
const decision: Decision = {
  id: 'd1', mapping: 'L-US', action: 'APPROVE', rowId: 'row1', lot: 'LOT-1', version: 1,
  part: 'FULL', predecessorId: null, sourceVersion: 2, evidenceRevision: 3, actorId: 'op', reason: '核准',
  purposes: ['CONTENT'], grants: [], from: at, until: null, at, level: 'product', attribute: 'thickness',
  value: '[15,35]', unit: 'mm',
}
function line(field: Line['field'], id: string, status: Line['status'] = 'PASS', mapping = 'L-US'): Line {
  return { field, status, reason: '', refs: [{
    mapping, decisionId: id, rowId: 'row1', lot: 'LOT-1', sourceVersion: 2, evidenceRevision: 3,
    attribute: 'thickness', value: '[15,35]', unit: 'mm',
  }] }
}
function report(...lines: Line[]) {
  return { blocked: lines.some(l => l.status === 'BLOCK'), ruleVersion: 'test', lines }
}
function state(): State {
  const original = report(line('spec', 'd1'), line('feature', 'another'))
  const file = { id: 'export', name: '旧版.txt', draftVersion: 1, at, available: false, actorId: 'op',
    readers: [], report: original, affectedFields: ['spec' as const] }
  return {
    assignmentRevision: 2, mapping: 'L-US', version: 8, draftVersion: 2, draft: { ...copy(null), title: '不展示稿件原文' },
    savedReport: original, report: report(line('spec', 'new', 'BLOCK'), line('feature', 'another')),
    editableShops: [], confirmed: false, requiresReview: true, canConfirm: false, generationBlock: '', exportReady: false, runs: [], deliveries: [file,
      { ...file, id: 'different', name: '无关稿.txt', report: report(line('spec', 'd1', 'PASS', 'L-JP')) }],
    listings: [{ mapping: 'L-US', sku: 'CABLE-01', variant: 'B', market: 'US' }],
  }
}

const load = vi.fn<(mapping?: string) => Promise<State | undefined>>()
const item = shallowRef(decision)
const text = () => document.body.textContent
const button = () => document.querySelector('button')!
const settle = () => new Promise(resolve => setTimeout(resolve, 0))
let app: ReturnType<typeof createApp>
beforeEach(() => {
  item.value = decision
  load.mockResolvedValue(state())
  app = createApp(() => h(CopyTrace, { decision: item.value, busy: false, load }))
  app.mount(document.body)
})
afterEach(() => {
  app.unmount()
  document.body.replaceChildren()
  load.mockReset()
})

it('按需读取本映射，保存时的引用即使已被替换也能查到当前阻断和历史文件', async () => {
  expect(load).not.toHaveBeenCalled()
  expect(button().textContent).toBe('查看文案引用')
  button().click()
  button().click()
  await settle()
  expect(load).toHaveBeenCalledOnce()
  expect(load).toHaveBeenCalledWith('L-US')
  expect(text()).toContain('当前保存稿 v2 · 参数 · 保存时引用 · 明确受影响')
  expect(text()).toContain('旧版.txt · 稿件 v1 · 参数 · 明确受影响')
  for (const excluded of ['不展示稿件原文', '无关稿.txt', '卖点']) expect(text()).not.toContain(excluded)
  expect(text()).toContain('未覆盖候选')
})

it('当前与保存时使用同一决定只列一次，重新读取仅按本位置判断交付影响', async () => {
  const data = state()
  data.report = report(line('spec', 'd1'))
  data.deliveries[0]!.affectedFields = ['feature']
  load.mockResolvedValueOnce(data)
  button().click()
  await settle()
  expect(text()).toContain('保存时与当前引用 · 仍符合')
  expect(text().match(/当前保存稿 v2/g)).toHaveLength(1)
  expect(text()).toContain('旧版.txt · 稿件 v1 · 参数 · 该位置未阻断')
  load.mockResolvedValueOnce({ ...data, savedReport: report(line('spec', 'another')),
    report: report(line('spec', 'd1', 'REVIEW')) })
  button().click()
  await settle()
  expect(text()).toContain('参数 · 当前引用 · 需核实')
  expect(text()).not.toContain('仍符合')
})

it('区分无引用、无稿、未覆盖与读取失败，不根据其他映射推测内容', async () => {
  const data = state()
  item.value = { ...decision, id: 'unknown' }
  await nextTick()
  load.mockResolvedValueOnce(data)
    .mockResolvedValueOnce({ ...data, savedReport: null, report: null, draft: null, deliveries: [] })
    .mockResolvedValueOnce({ ...data, savedReport: null })
    .mockResolvedValueOnce({ ...data, listings: [] })
    .mockResolvedValueOnce(undefined)
  for (const message of ['未引用此决定', '暂无保存稿', '部分引用未覆盖', '读取失败', '读取失败']) {
    button().click()
    await settle()
    expect(text()).toContain(message)
    expect(text()).not.toContain('旧版.txt')
  }
})

it('重读决定后丢弃迟到结果，历史或仅答复的决定没有查询入口', async () => {
  let finish!: (data: State) => void
  load.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
  button().click()
  item.value = { ...decision, mapping: 'L-JP' }
  await nextTick()
  finish(state())
  await settle()
  expect(text()).not.toContain('旧版.txt')
  expect(button().disabled).toBe(false)
  item.value = { ...decision, mapping: 'H-A' }
  await nextTick()
  expect(button()).toBeNull()
  item.value = { ...decision, purposes: ['ANSWER'] }
  await nextTick()
  expect(button()).toBeNull()
})
