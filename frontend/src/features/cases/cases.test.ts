import { describe, expect, it } from 'vitest'
import { communication, when, type Activity, type Kind } from './cases'

const activity = (kind: Kind, ref: string | null = null, draft: string | null = null): Activity => ({
  revision: 1, actor: 'local', kind, ref, draft, observed: null, at: '', stale: false,
})

describe('日店工单', () => {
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
