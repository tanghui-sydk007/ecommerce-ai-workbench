import { createApp, nextTick } from 'vue'
import { describe, expect, it, vi } from 'vitest'
import CorrectionPanel from './CorrectionPanel.vue'
import type { CorrectionBoard } from './corrections'

function sampleBoard(overrides?: Partial<CorrectionBoard>): CorrectionBoard {
  return {
    corrections: [
      {
        id: 'corr-1',
        mapping: 'L-JP',
        slotKey: 'image-2',
        goalKey: 'img2-35mm',
        expectedValue: '35 mm',
        targetRev: 'V2',
        operationRef: 'change-1',
        changedAt: '2026-12-12T01:00:00Z',
        ownerId: 'u-op',
        verifierId: 'u-cs',
        dueAt: '2026-12-12T03:00:00Z',
        revision: 1,
        closed: false,
        closedAt: null,
        reopenCount: 1,
        linkedCaseCount: 1,
        status: {
          currentDisplay: 'MATCH',
          targetDisplay: 'MATCH',
          submission: 'ACCEPTED',
          latestValue: '35 mm',
          asOf: '2026-12-12T02:00:00Z',
          currentVerified: true,
          changeVerified: true,
          submissionVerified: true,
          timeline: [
            { evidenceId: 'ev-1', historyOnly: false, note: '目标位置与修订均相符' },
            { evidenceId: 'ev-2', historyOnly: true, note: '较早观察截图，仅补历史，不回退较新结论' },
          ],
        },
        evidence: [],
        closures: [],
        reused: false,
      },
    ],
    cases: [
      {
        caseId: 'case-1',
        ticket: 'T-JP-1',
        edition: 'B',
        communicationEnded: true,
        closed: false,
        activeClosureResult: null,
        reopenCount: 1,
        eligibility: {
          canResolve: true,
          canExclude: false,
          canStopUnresolved: false,
          missingItems: [],
        },
        requirements: [
          {
            requirementId: 'req-1',
            itemKey: 'img-v2',
            proofKind: 'DISPLAY_CHANGE',
            required: true,
            correctionId: 'corr-1',
            storedStatus: 'OPEN',
            excludedReason: null,
            satisfied: true,
            pendingGap: null,
          },
        ],
        closures: [
          {
            closureId: 'cl-1',
            cycle: 1,
            result: 'RESOLVED',
            actorId: 'u-op',
            reason: '首次核实完成',
            residualRisk: null,
            reviewCondition: null,
            closedAt: '2026-12-12T02:10:00Z',
            reopenedBy: 'u-cs',
            reopenedAt: '2026-12-12T03:00:00Z',
            reopenReason: '12时回退至45 mm',
          },
        ],
      },
      {
        caseId: 'case-2',
        ticket: 'T-JP-2',
        edition: 'B',
        communicationEnded: true,
        closed: true,
        activeClosureResult: 'RESOLVED',
        reopenCount: 0,
        eligibility: {
          canResolve: false,
          canExclude: true,
          canStopUnresolved: false,
          missingItems: [],
        },
        requirements: [
          {
            requirementId: 'req-2',
            itemKey: 'img-curr',
            proofKind: 'DISPLAY_CURRENT',
            required: true,
            correctionId: 'corr-1',
            storedStatus: 'EXCLUDED',
            excludedReason: '第2单证实为错发',
            satisfied: true,
            pendingGap: null,
          },
        ],
        closures: [],
      },
    ],
    candidates: [
      {
        mapping: 'L-JP',
        edition: 'B',
        suggestedGoalKey: 'l-jp-b-image-thickness',
        caseIds: ['case-1', 'case-2'],
        distinctOrders: 2,
        candidateOnly: true,
        note: '候选共因线索（仅辅助归类，须主责人核实拆合，不得自动派单或结案）',
      },
    ],
    feedbackRate: {
      observedOrders: 2,
      comparableOrders: null,
      ratePercent: null,
      denominatorStatus: 'UNKNOWN',
      note: '缺少同口径订单分母',
    },
    ...overrides,
  }
}

async function flush() {
  for (let i = 0; i < 4; i++) {
    await Promise.resolve()
    await nextTick()
  }
}

describe('CorrectionPanel', () => {
  it('renders localized states, preserves post-write notice, and dispatches/updates/verifies/closes', async () => {
    const load = vi.fn(async (parts: string[]) => {
      if (parts.length === 1 && parts[0] === 'corrections') return sampleBoard()
      return { ok: true }
    })
    const host = document.createElement('div')
    document.body.appendChild(host)
    const app = createApp(CorrectionPanel, {
      session: { actor: 'op' },
      staff: { 'u-op': '林夏', 'u-cs': '陈默' },
      busy: false,
      load,
    })
    app.mount(host)
    await flush()

    expect(host.textContent).toContain('分母未知（仅报去重订单数）')
    expect(host.textContent).toContain('候选共因线索（仅辅助归类，禁止自动结案）')
    expect(host.textContent).toContain('当前页面：已相符')
    expect(host.textContent).toContain('已受理（不代替前台展示核验）')
    expect(host.textContent).toContain('[仅历史] 较早观察截图')
    expect(host.textContent).toContain('已重开')
    expect(host.textContent).toContain('已排除（第2单证实为错发）')

    const clickByText = async (label: string) => {
      const btn = [...host.querySelectorAll('button')].find(b => b.textContent?.includes(label))
      expect(btn, `button '${label}'`).toBeTruthy()
      btn!.click()
      await flush()
    }

    await clickByText('派发或复用共享纠正')
    expect(load).toHaveBeenCalledWith(['corrections', 'dispatch'], expect.objectContaining({
      mapping: 'L-JP',
      slotKey: 'image-2',
      goalKey: 'img2-35mm',
    }))
    // Regression: post-write refresh must keep success notice visible.
    expect(host.querySelector('[role="status"]')?.textContent).toContain('已派发或复用同一进行中的共享纠正事项')

    await clickByText('人工确认完成此纠正')
    expect(load).toHaveBeenCalledWith(['corrections', 'corr-1', 'close'], expect.objectContaining({
      result: 'RESOLVED',
    }))

    await clickByText('按理由排除')
    expect(load).toHaveBeenCalledWith(
      ['corrections', 'cases', 'case-1', 'requirements', 'req-1', 'exclude'],
      expect.objectContaining({ reason: expect.stringContaining('错发') }),
    )

    await clickByText('绑定必需证明项')
    expect(load).toHaveBeenCalledWith(
      ['corrections', 'cases', 'case-1', 'requirements'],
      expect.objectContaining({ itemKey: 'img-v2', proofKind: 'DISPLAY_CHANGE', correctionId: 'corr-1' }),
    )

    await clickByText('人工结案（已解决）')
    expect(load).toHaveBeenCalledWith(
      ['corrections', 'cases', 'case-1', 'close'],
      expect.objectContaining({ result: 'RESOLVED' }),
    )

    const inputs = [...host.querySelectorAll('input')]
    const eventInput = inputs.find(i => i.placeholder.includes('obs-11'))!
    const refInput = inputs.find(i => i.placeholder.includes('shot/obs-11.png'))!
    eventInput.value = 'obs-12'
    eventInput.dispatchEvent(new Event('input'))
    refInput.value = 'shot/obs-12.png'
    refInput.dispatchEvent(new Event('input'))
    await flush()
    await clickByText('提交核验证据')
    expect(load).toHaveBeenCalledWith(
      ['corrections', 'corr-1', 'evidence'],
      expect.objectContaining({ eventKey: 'obs-12', evidenceRef: 'shot/obs-12.png' }),
    )

    // Regression: comparableOrders < observedOrders triggers inline validation and does NOT send invalid GET.
    const denomInput = inputs.find(i => i.placeholder.includes('未知则留空'))!
    const callsBefore = load.mock.calls.length
    denomInput.value = '1'
    denomInput.dispatchEvent(new Event('input'))
    await flush()
    await clickByText('刷新核验看板')
    expect(load.mock.calls.length).toBe(callsBefore)
    expect(host.querySelector('[role="status"]')?.textContent).toContain('不小于已观察订单数')

    denomInput.value = '100'
    denomInput.dispatchEvent(new Event('input'))
    await flush()
    await clickByText('刷新核验看板')
    expect(load).toHaveBeenCalledWith(['corrections'], undefined, { comparableOrders: '100' })

    app.unmount()
    host.remove()
  })

  it('hides closeCorrection button when operationRef is set but submission receipt is not yet ACCEPTED', async () => {
    const board = sampleBoard()
    board.corrections[0]!.status.submission = 'UNKNOWN'
    board.corrections[0]!.status.submissionVerified = false
    const load = vi.fn(async () => board)

    const host = document.createElement('div')
    document.body.appendChild(host)
    const app = createApp(CorrectionPanel, {
      session: { actor: 'op' },
      staff: { 'u-op': '林夏' },
      busy: false,
      load,
    })
    app.mount(host)
    await flush()

    expect(host.textContent).toContain('待受理')
    expect(host.textContent).not.toContain('人工确认完成此纠正')

    app.unmount()
    host.remove()
  })

  it('displays computed feedback rate when denominator is known', async () => {
    const load = vi.fn(async () => sampleBoard({
      feedbackRate: {
        observedOrders: 2,
        comparableOrders: 100,
        ratePercent: 2.0,
        denominatorStatus: 'KNOWN',
        note: '按同口径去重订单计算',
      },
    }))
    const host = document.createElement('div')
    document.body.appendChild(host)
    const app = createApp(CorrectionPanel, {
      session: { actor: 'op' },
      staff: { 'u-op': '林夏' },
      busy: false,
      load,
    })
    app.mount(host)
    await flush()

    expect(host.textContent).toContain('2.00%')
    expect(host.textContent).toContain('2/100')

    app.unmount()
    host.remove()
  })

  it('renders superseded reopened correction as merged and hides active mutation buttons', async () => {
    const board = sampleBoard()
    board.corrections[0]!.closed = true
    board.corrections[0]!.superseded = true
    board.corrections[0]!.closedAt = '2026-12-12T02:10:00Z'
    board.corrections[0]!.reopenCount = 1
    const load = vi.fn(async () => board)

    const host = document.createElement('div')
    document.body.appendChild(host)
    const app = createApp(CorrectionPanel, {
      session: { actor: 'op' },
      staff: { 'u-op': '林夏' },
      busy: false,
      load,
    })
    app.mount(host)
    await flush()

    expect(host.textContent).toContain('已重开（已归并至活跃纠正）')
    expect(host.textContent).not.toContain('人工确认完成此纠正')
    expect(host.textContent).not.toContain('按上方表单变更目标并重验')

    app.unmount()
    host.remove()
  })
})
