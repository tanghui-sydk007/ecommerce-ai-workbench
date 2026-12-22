import { describe, expect, it } from 'vitest'
import { createApp } from 'vue'
import CaseDetail from './CaseDetail.vue'
import { communication, when, type Activity, type Detail, type Kind } from './cases'

const activity = (kind: Kind, ref: string | null = null, draft: string | null = null): Activity => ({
  revision: 1, actor: 'local', kind, ref, draft, observed: null, at: '2026-12-12T10:15:00+09:00', stale: false,
})

describe('日店工单', () => {
  it.each([true, false])('重开后独立显示本轮核证入口，可用 %s', (receiptAvailable) => {
    const at = '2026-12-12T10:30:00+09:00'
    const old = { ...activity('RECEIPT', '首轮发送'), observed: '2026-12-12T10:10:00+09:00' }
    const data = {
      item: { ticket: 'JP', due: at, mine: true, ended: false },
      mail: [{ message: 'again', revision: 1, received: at }], history: [old, { ...activity('END'), revision: 2 }],
      handoffs: [], policies: [], receiptAvailable,
      advice: { maximumOnly: true, citations: [{ decision: 'ok', value: '35', unit: 'mm' }] },
    } as unknown as Detail
    const root = document.createElement('div')
    const app = createApp(CaseDetail, { data, staff: {}, busy: false, back: '#' })
    app.mount(root)
    try {
      expect.soft(root.querySelector('.case-status')?.textContent).toContain('发送未核实')
      expect.soft(root.textContent).toContain('首轮发送')
      expect.soft(root.textContent?.includes('核对发送凭据')).toBe(receiptAvailable)
      expect.soft(root.textContent).toContain('厚度上限 35 mm')
    } finally {
      app.unmount()
    }
  })

  it.each([
    ['45 mm', '35 mm', true],
    ['35 mm', '35 mm', false],
    ['3.5 cm', '35 mm', false],
    ['未识别', '35 mm', false],
    [null, '35 mm', false],
  ] as const)('按图文观测 %s 和 %s 判断差异', (image, body, different) => {
    const observed = '2026-12-10T12:00:00+09:00'
    const data = {
      item: { ticket: 'JP', due: observed, ended: false },
      mail: [], history: [], handoffs: [], policies: [],
      advice: { citations: [], page: { mapping: 'L-JP', position: 'image-2', image, body, observed } },
    } as unknown as Detail
    const root = document.createElement('div')
    const app = createApp(CaseDetail, { data, staff: {}, busy: false, back: '#' })
    app.mount(root)
    try {
      expect(root.textContent).toContain('历史快照')
      expect(root.textContent).toContain('当前展示待核')
      expect(root.textContent).toContain('缺购买时页面，无法确定买家当时所见')
      expect(root.textContent?.includes('矛盾')).toBe(different)
    } finally {
      app.unmount()
    }
  })

  it('没有可靠快照时保留待核信息，区分已知政策时点、缺时间和未知事件', () => {
    const at = '2026-10-12T10:00:00+09:00'
    const data = {
      item: { ticket: 'JP', due: at, ended: false },
      mail: [], history: [], handoffs: [],
      policies: [
        { name: '下单规则', event: 'ORDER', at, rule: null, noCoverage: true },
        { name: '申请规则', event: 'APPLICATION', at: null, rule: null },
        { name: '其他规则', event: 'UNKNOWN', at: null, rule: null },
      ],
      advice: { citations: [{ decision: 'ok' }], page: null },
    } as unknown as Detail
    const root = document.createElement('div')
    const app = createApp(CaseDetail, { data, staff: {}, busy: false, back: '#' })
    app.mount(root)
    try {
      expect(root.textContent).toContain('当前展示待核')
      expect(root.textContent).toContain('缺购买时页面')
      expect(root.textContent).not.toContain('矛盾')
      const rows = root.querySelectorAll('.case-policy p')
      expect(rows[0]?.textContent).toMatch(/下单 10\/12 10:00.*无覆盖版本/)
      expect(rows[1]?.textContent).toContain('申请时间待补')
      expect(rows[2]?.textContent).toContain('事件待补')
    } finally {
      app.unmount()
    }
  })

  it('采纳、原渠道送达和沟通结束相互独立', () => {
    const adoption = activity('ADOPT', null, 'ありがとうございます。')
    const receipt = activity('RECEIPT', '原单发送凭据')
    const outcome = activity('END', '原单处理结果')
    expect(communication([adoption], false)).toMatchObject({ draftStatus: '已采纳', receipt: '发送未核实', result: '沟通中' })
    expect(communication([adoption, outcome], true)).toMatchObject({ receipt: '发送未核实', result: '沟通已结束' })
    expect(communication([adoption, receipt], false)).toMatchObject({ receipt: receipt.ref, result: '沟通中' })
    expect(communication([adoption, receipt, outcome], true)).toMatchObject({ receipt: receipt.ref, result: '沟通已结束' })
  })

  it('发送轮次按来源时间判断，迟到的旧凭据不能替代本轮核证', () => {
    const mail = [{ message: 'm', excerpt: '', revision: 1, received: '2026-12-12T10:30:00+09:00' }]
    const earlier = { ...activity('RECEIPT', '第一轮'), observed: '2026-12-12T01:10:00Z' }
    const current = { ...activity('RECEIPT', '第二轮'), observed: '2026-12-12T05:00:00Z' }
    expect(communication([earlier], false, mail).receipt).toBe('发送未核实')
    expect(communication([current, earlier], false, mail).receipt).toBe('第二轮')
    expect(communication([earlier, current], false, mail).receipt).toBe('第二轮')
  })

  it('空凭据与弃用稿不得冒充已发送', () => {
    const result = communication([activity('DRAFT', null, '旧稿'), activity('DISCARD'), activity('RECEIPT', '')], false)
    expect(result).toMatchObject({ receipt: '发送未核实', draft: '', draftStatus: '已放弃' })
  })

  it('改期按日店时区跨日显示', () => {
    expect(when('2026-12-09T15:00:00Z')).toContain('12/10 00:00')
  })
})
