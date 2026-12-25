import { describe, expect, it } from 'vitest'
import { createApp, nextTick } from 'vue'
import CaseDetail from './CaseDetail.vue'
import { communication, when, type Activity, type Detail, type Kind } from './cases'

const activity = (kind: Kind, ref: string | null = null, draft: string | null = null): Activity => ({
  revision: 1, actor: 'local', kind, ref, draft, observed: null, at: '2026-12-12T10:15:00+09:00', stale: false,
})

describe('日店工单', () => {
  it('暂停安装咨询时不再提示补厚度或标签', () => {
    const data = {
      item: { ticket: 'JP', due: '2026-12-12T05:00:00Z', mine: true, ended: false },
      line: 'one', lineCount: 1, mail: [], history: [], handoffs: [], policies: [],
      intake: { intent: '意图待核', needsReview: true }, advice: { citations: [], next: '转人工核对当前诉求' },
    } as unknown as Detail
    const root = document.createElement('div')
    const app = createApp(CaseDetail, { data, staff: {}, busy: false, back: '#' })
    app.mount(root)
    try {
      expect(root.textContent).toContain('核对当前诉求')
      expect(root.textContent).not.toMatch(/厚度待核|实物款式待核|补充标签|采纳拟答/)
    } finally {
      app.unmount()
    }
  })

  it.each([true, false])('重开后独立显示本轮核证入口，可用 %s', (receiptAvailable) => {
    const at = '2026-12-12T10:30:00+09:00'
    const old = { ...activity('RECEIPT', '首轮发送'), observed: '2026-12-12T10:10:00+09:00' }
    const data = {
      item: { ticket: 'JP', due: at, mine: true, ended: false },
      mail: [{ message: 'again', revision: 1, received: at }], history: [old, { ...activity('END'), revision: 2 }],
      handoffs: [], policies: [], receiptAvailable, outcomeAvailable: receiptAvailable,
      advice: { maximumOnly: true, citations: [{ decision: 'ok', value: '35', unit: 'mm' }] },
    } as unknown as Detail
    const root = document.createElement('div')
    const app = createApp(CaseDetail, { data, staff: {}, busy: false, back: '#' })
    app.mount(root)
    try {
      expect.soft(root.querySelector('.case-status')?.textContent).toContain('发送未核实')
      expect.soft(root.textContent).toContain('首轮发送')
      expect.soft(root.textContent?.includes('核对发送凭据')).toBe(receiptAvailable)
      expect.soft(root.textContent?.includes('核对沟通结束记录')).toBe(receiptAvailable)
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

  it.each([0, 1, 500, 600, 999, 1000])('晚 %i 微秒的新信与历史发送分轮', (micros) => {
    const mail = [{ message: 'm', excerpt: '', revision: 1,
      received: '2026-12-12T14:00:00.' + String(micros).padStart(6, '0') + '+09:00' }]
    const sent = { ...activity('RECEIPT', '同秒'), observed: '2026-12-12T05:00:00Z' }
    expect(communication([sent], false, mail).receipt).toBe(micros ? '发送未核实' : '同秒')
  })

  it('乱序补录同毫秒内的旧发送凭据不覆盖较新证据', () => {
    const mail = [{ message: 'm', excerpt: '', revision: 1, received: '2026-12-12T05:00:00.000200Z' }]
    const latest = { ...activity('RECEIPT', '新'), observed: '2026-12-12T14:00:00.0008+09:00' }
    const earlier = { ...activity('RECEIPT', '旧'), observed: '2026-12-12T05:00:00.000220Z' }
    for (const events of [[latest, earlier], [earlier, latest]]) {
      expect(communication(events, false, mail).receipt).toBe('新')
    }
  })

  it.each([true, false])('问候、落款组合幂等且不允许改动正文，问候优先 %s', async (first) => {
    const data = {
      item: { ticket: 'JP', due: '2026-12-12T05:00:00Z', mine: true, ended: false },
      mail: [], history: [], handoffs: [], policies: [], advice: { citations: [], publicText: '本文。' },
    } as unknown as Detail
    const root = document.createElement('div')
    const app = createApp(CaseDetail, { data, staff: {}, busy: false, back: '#' })
    app.mount(root)
    try {
      const action = (title: string) => Array.from(root.querySelectorAll('button')).find(b => b.textContent === title)!
      const area = root.querySelector('textarea')!
      const order = ['添加问候', '添加落款']
      for (const name of first ? order : order.reverse()) {
        action(name).click()
        action(name).click()
      }
      await nextTick()
      expect(area.value).toBe('ご連絡ありがとうございます。本文。よろしくお願いいたします。')
      area.value += '追加'
      area.dispatchEvent(new Event('input'))
      await nextTick()
      expect(action('保存拟答').disabled && action('采纳拟答').disabled).toBe(true)
      action('恢复正文').click()
      await nextTick()
      expect(area.value).toBe('本文。')
    } finally {
      app.unmount()
    }
  })

  it('空凭据与弃用稿不得冒充已发送', () => {
    const result = communication([activity('DRAFT', null, '旧稿'), activity('DISCARD'), activity('RECEIPT', '')], false)
    expect(result).toMatchObject({ receipt: '发送未核实', draft: '', draftStatus: '已放弃' })
  })

  it('改期按日店时区跨日显示', () => {
    expect(when('2026-12-09T15:00:00Z')).toContain('12/10 00:00')
  })

  it('已结束工单缺项或未闭环时保留待核建议，已核答复闭环时仅提示页面独立核实', () => {
    const due = '2026-12-12T05:00:00Z'
    const incomplete = {
      item: { ticket: 'JP-1', due, ended: true },
      lineCount: 1, conflict: false,
      mail: [], history: [], handoffs: [], policies: [],
      intake: { model: 'v', language: 'ja-JP', intent: '安装适配', product: '桌下理线架', measurement: '40 mm', needsReview: false },
      advice: { next: '仅追问实物标签上的款式和批次', citations: [], page: null, maximumOnly: false, resolved: false },
    } as unknown as Detail
    const maxOnlyUnresolved = {
      ...incomplete,
      intake: { model: 'v', language: 'ja-JP', intent: '安装适配', product: '桌下理线架', measurement: '30 mm', needsReview: false },
      advice: {
        next: '仅核实厚度上限，完整范围和边界待补',
        citations: [{ decision: 'd1', version: 1, evidenceRevision: 1, value: '35', unit: 'mm' }],
        page: null, maximumOnly: true, resolved: false,
      },
    } as unknown as Detail
    const complete = {
      ...incomplete,
      advice: {
        next: '只说明已核厚度条件，当前展示待核，购买时页面与责任待查',
        citations: [{ decision: 'd1', version: 1, evidenceRevision: 1, value: '35', unit: 'mm' }],
        page: null, maximumOnly: true, resolved: true,
      },
    } as unknown as Detail

    for (const [data, expectedPending] of [
      [incomplete, '仅追问实物标签上的款式和批次'],
      [maxOnlyUnresolved, '仅核实厚度上限，完整范围和边界待补'],
      [complete, null],
    ] as const) {
      const root = document.createElement('div')
      const app = createApp(CaseDetail, { data, staff: {}, busy: false, back: '#' })
      app.mount(root)
      try {
        const text = root.querySelector('.case-next p')?.textContent ?? ''
        expect(text).toContain('原工单沟通已结束')
        expect(text).toContain('页面问题仍需独立核实')
        if (expectedPending) {
          expect(text).toContain(expectedPending)
        } else {
          expect(text).toBe('原工单沟通已结束，页面问题仍需独立核实。')
        }
      } finally {
        app.unmount()
      }
    }
  })
})
