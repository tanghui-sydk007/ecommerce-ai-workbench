import { describe, expect, it } from 'vitest'
import { createApp } from 'vue'
import CaseDetail from './CaseDetail.vue'
import { communication, when, type Activity, type Detail, type Kind } from './cases'

const activity = (kind: Kind, ref: string | null = null, draft: string | null = null): Activity => ({
  revision: 1, actor: 'local', kind, ref, draft, observed: null, at: '', stale: false,
})

describe('日店工单', () => {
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
      expect(root.textContent).toContain('缺购买时页面，无法确定买家当时所见')
      expect(root.textContent?.includes('矛盾')).toBe(different)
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

  it('空凭据与弃用稿不得冒充已发送', () => {
    const result = communication([activity('DRAFT', null, '旧稿'), activity('DISCARD'), activity('RECEIPT', '')], false)
    expect(result).toMatchObject({ receipt: '发送未核实', draft: '', draftStatus: '已放弃' })
  })

  it('改期按日店时区跨日显示', () => {
    expect(when('2026-12-09T15:00:00Z')).toContain('12/10 00:00')
  })
})
