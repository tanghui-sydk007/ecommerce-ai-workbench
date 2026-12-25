<script setup lang="ts">
import { ref, shallowRef, watch } from 'vue'
import { when } from './cases'
import {
  closureResultLabels,
  displayStateLabels,
  proofKindLabels,
  submissionStateLabels,
  type ClosureResult,
  type CorrectionBoard,
  type CorrectionView,
  type EvidenceKind,
  type ProofKind,
} from './corrections'

const props = defineProps<{
  session: object
  staff: Record<string, string>
  busy: boolean
  load: <T>(parts: string[], body?: object, query?: Record<string, string>) => Promise<T | undefined>
}>()

const board = shallowRef<CorrectionBoard>()
const notice = ref('')
const comparableOrders = ref('')

// Dispatch / target-update form
const mapping = ref('L-JP')
const slotKey = ref('image-2')
const goalKey = ref('img2-35mm')
const expectedValue = ref('35 mm')
const targetRev = ref('V2')
const operationRef = ref('change-1')
const changedAt = ref('2026-12-12T01:00:00Z')
const targetUpdateReason = ref('')

// Evidence form
const selectedCorrectionId = ref('')
const evidenceKind = ref<EvidenceKind>('OBSERVATION')
const evidenceEventKey = ref('')
const evidenceValue = ref('35 mm')
const evidenceRev = ref('V2')
const evidenceOpRef = ref('change-1')
const evidenceRef = ref('')
const evidenceObservedAt = ref('2026-12-12T02:00:00Z')
const evidenceReceivedAt = ref('2026-12-12T02:00:10Z')

// Case requirement form
const reqCaseId = ref('')
const reqItemKey = ref('img-v2')
const reqProofKind = ref<ProofKind>('DISPLAY_CHANGE')

// Exclusion / misship / closure inputs
const excludeReason = ref('第二单核实为错发，解除与错图纠正关联')
const misshipNote = ref('仓内复核实物标签确认为错发，已补发 B 款')
const closeReason = ref('核实证据齐全，经主责人确认结案')
const residualRisk = ref('')
const reviewCondition = ref('')

function canCloseCorrection(c: CorrectionView) {
  return !c.closed && c.status.changeVerified && (!c.operationRef || c.status.submissionVerified)
}

async function refresh(clearNotice = true) {
  if (clearNotice) notice.value = ''
  const denom = String(comparableOrders.value ?? '').trim()
  if (denom) {
    const parsed = Number(denom)
    const minObserved = board.value?.feedbackRate.observedOrders ?? 0
    if (!Number.isInteger(parsed) || parsed < 1 || parsed < minObserved) {
      notice.value = minObserved > 0
        ? `同口径订单分母须为不小于已观察订单数（${minObserved}）的正整数。`
        : '同口径订单分母须为正整数。'
      return
    }
  }
  const data = await props.load<CorrectionBoard>(['corrections'], undefined, denom ? { comparableOrders: denom } : undefined)
  if (!data) return
  board.value = data
  if (!data.corrections.some(c => c.id === selectedCorrectionId.value)) {
    selectedCorrectionId.value = data.corrections[0]?.id ?? ''
  }
  if (!data.cases.some(c => c.caseId === reqCaseId.value)) {
    reqCaseId.value = data.cases[0]?.caseId ?? ''
  }
}

async function dispatchCorrection() {
  if (props.busy) return
  if (!mapping.value.trim() || !slotKey.value.trim() || !goalKey.value.trim()
      || !expectedValue.value.trim() || !targetRev.value.trim() || !changedAt.value.trim()) {
    notice.value = '请完整填写映射、稳定位置、规范目标键、期望值、目标修订与变更时间。'
    return
  }
  const saved = await props.load(['corrections', 'dispatch'], {
    requestId: crypto.randomUUID(),
    mapping: mapping.value.trim(),
    slotKey: slotKey.value.trim(),
    goalKey: goalKey.value.trim(),
    expectedValue: expectedValue.value.trim(),
    targetRev: targetRev.value.trim(),
    operationRef: operationRef.value.trim() || null,
    changedAt: changedAt.value.trim(),
  })
  if (saved) {
    notice.value = '已派发或复用同一进行中的共享纠正事项。'
    await refresh(false)
  }
}

async function updateCorrectionTarget(c: CorrectionView) {
  if (props.busy) return
  if (!goalKey.value.trim() || !expectedValue.value.trim() || !targetRev.value.trim()
      || !changedAt.value.trim() || !targetUpdateReason.value.trim()) {
    notice.value = '变更纠正目标须完整填写目标键、期望值、目标修订、变更时间与理由，并按新目标重新核验。'
    return
  }
  const saved = await props.load(['corrections', c.id, 'target'], {
    requestId: crypto.randomUUID(),
    expectedRevision: c.revision,
    goalKey: goalKey.value.trim(),
    expectedValue: expectedValue.value.trim(),
    targetRev: targetRev.value.trim(),
    operationRef: operationRef.value.trim() || null,
    changedAt: changedAt.value.trim(),
    reason: targetUpdateReason.value.trim(),
  })
  if (saved) {
    targetUpdateReason.value = ''
    notice.value = '已变更共享纠正目标并要求按新目标重新核验。'
    await refresh(false)
  }
}

async function submitEvidence() {
  if (props.busy) return
  if (!selectedCorrectionId.value || !evidenceEventKey.value.trim() || !evidenceRef.value.trim()) {
    notice.value = '请先选择纠正事项并填写事件标识与证据引用。'
    return
  }
  const saved = await props.load(['corrections', selectedCorrectionId.value, 'evidence'], {
    requestId: crypto.randomUUID(),
    kind: evidenceKind.value,
    source: 'manual-review',
    eventKey: evidenceEventKey.value.trim(),
    sourceRev: '1',
    observedValue: evidenceKind.value === 'OBSERVATION' ? evidenceValue.value.trim() : null,
    observedRev: evidenceRev.value.trim() || null,
    operationRef: evidenceOpRef.value.trim() || null,
    coverage: 'CLEAR',
    evidenceRef: evidenceRef.value.trim(),
    observedAt: evidenceObservedAt.value.trim(),
    receivedAt: evidenceReceivedAt.value.trim(),
  })
  if (saved) {
    notice.value = '已按观察时间登记证据并重算受影响核验项。'
    await refresh(false)
  }
}

async function attachRequirement() {
  if (props.busy) return
  if (!reqCaseId.value || !reqItemKey.value.trim()) {
    notice.value = '请先选择问题并填写必需项键。'
    return
  }
  const needsCorr = reqProofKind.value === 'DISPLAY_CURRENT'
    || reqProofKind.value === 'DISPLAY_CHANGE'
    || reqProofKind.value === 'SUBMISSION'
  if (needsCorr && !selectedCorrectionId.value) {
    notice.value = '该证明类型须关联一个共享纠正事项。'
    return
  }
  const saved = await props.load(['corrections', 'cases', reqCaseId.value, 'requirements'], {
    requestId: crypto.randomUUID(),
    itemKey: reqItemKey.value.trim(),
    proofKind: reqProofKind.value,
    required: true,
    correctionId: needsCorr ? selectedCorrectionId.value : null,
  })
  if (saved) {
    notice.value = '已为该问题绑定独立必需证明项。'
    await refresh(false)
  }
}

async function excludeReq(caseId: string, requirementId: string) {
  if (props.busy) return
  if (!excludeReason.value.trim()) {
    notice.value = '排除必需项须填写明确理由。'
    return
  }
  const saved = await props.load(['corrections', 'cases', caseId, 'requirements', requirementId, 'exclude'], {
    requestId: crypto.randomUUID(),
    reason: excludeReason.value.trim(),
  })
  if (saved) {
    notice.value = '已按理由排除该问题的单项关联，不影响其他问题引用的共享纠正。'
    await refresh(false)
  }
}

async function verifyMisshipReq(caseId: string, requirementId: string) {
  if (props.busy) return
  if (!misshipNote.value.trim()) {
    notice.value = '登记错发核实须填写实物/发运核实依据。'
    return
  }
  const saved = await props.load(['corrections', 'cases', caseId, 'requirements', requirementId, 'verify-misship'], {
    requestId: crypto.randomUUID(),
    note: misshipNote.value.trim(),
  })
  if (saved) {
    notice.value = '已登记该问题的错发实物核实凭据。'
    await refresh(false)
  }
}

async function closeCase(caseId: string, result: ClosureResult) {
  if (props.busy) return
  if (!closeReason.value.trim()) {
    notice.value = '显式结案须填写结案说明。'
    return
  }
  if (result === 'UNRESOLVED_STOPPED' && (!residualRisk.value.trim() || !reviewCondition.value.trim())) {
    notice.value = '未解决停止须同时填写残余风险与复查条件。'
    return
  }
  const saved = await props.load(['corrections', 'cases', caseId, 'close'], {
    requestId: crypto.randomUUID(),
    result,
    reason: closeReason.value.trim(),
    residualRisk: result === 'UNRESOLVED_STOPPED' ? residualRisk.value.trim() : null,
    reviewCondition: result === 'UNRESOLVED_STOPPED' ? reviewCondition.value.trim() : null,
  })
  if (saved) {
    notice.value = '已由当前获权人员显式结案。'
    await refresh(false)
  }
}

async function closeCorrection(correctionId: string) {
  if (props.busy) return
  if (!closeReason.value.trim()) {
    notice.value = '确认共享纠正完成须填写说明。'
    return
  }
  const saved = await props.load(['corrections', correctionId, 'close'], {
    requestId: crypto.randomUUID(),
    result: 'RESOLVED',
    reason: closeReason.value.trim(),
  })
  if (saved) {
    notice.value = '共享纠正已显式确认完成。'
    await refresh(false)
  }
}

watch(() => props.session, () => void refresh(), { immediate: true })
</script>

<template>
  <section class="correction-panel" aria-label="共享纠正与独立结案">
    <div class="case-heading">
      <h2>共享纠正、证据时间线与独立结案</h2>
      <div class="case-actions">
        <label>同口径订单分母
          <input v-model="comparableOrders" type="number" min="1" placeholder="未知则留空" />
        </label>
        <button :disabled="busy" @click="refresh()">刷新核验看板</button>
      </div>
    </div>
    <p v-if="notice" role="status">{{ notice }}</p>

    <template v-if="board">
      <div class="case-counts" aria-label="反馈率口径">
        <span>去重观察订单 <b>{{ board.feedbackRate.observedOrders }}</b></span>
        <span v-if="board.feedbackRate.denominatorStatus === 'KNOWN'">
          同口径反馈率 <b>{{ board.feedbackRate.ratePercent?.toFixed(2) }}%</b>（{{ board.feedbackRate.observedOrders }}/{{ board.feedbackRate.comparableOrders }}）
        </span>
        <span v-else>反馈率 <b>分母未知（仅报去重订单数）</b></span>
      </div>

      <div v-if="board.candidates.length" class="correction-candidates">
        <h3>候选共因线索（仅辅助归类，禁止自动结案）</h3>
        <p v-for="cand in board.candidates" :key="cand.mapping + '-' + cand.edition">
          <strong>{{ cand.mapping }} · {{ cand.edition }} 款</strong> · {{ cand.distinctOrders }} 笔去重订单 · 建议目标键 <code>{{ cand.suggestedGoalKey }}</code> · {{ cand.note }}
        </p>
      </div>

      <div class="correction-grid">
        <section>
          <h3>派发 / 复用共享纠正</h3>
          <div class="correction-form">
            <label>映射 <input v-model="mapping" /></label>
            <label>稳定位置 <input v-model="slotKey" /></label>
            <label>规范目标键 <input v-model="goalKey" /></label>
            <label>期望值 <input v-model="expectedValue" /></label>
            <label>目标修订 <input v-model="targetRev" /></label>
            <label>操作号 <input v-model="operationRef" /></label>
            <label>变更时间 (UTC ISO) <input v-model="changedAt" /></label>
            <label>目标变更理由（改目标时必填） <input v-model="targetUpdateReason" placeholder="例如：补充日文图尺码口径" /></label>
            <button class="primary" :disabled="busy" @click="dispatchCorrection">派发或复用共享纠正</button>
          </div>

          <h3>进行中与历史纠正（{{ board.corrections.length }}）</h3>
          <p v-if="!board.corrections.length" class="case-muted">暂无共享纠正事项。</p>
          <article v-for="c in board.corrections" :key="c.id" class="correction-card">
            <strong>{{ c.mapping }} · {{ c.slotKey }} · {{ c.goalKey }}</strong>
            <p class="case-muted">
              目标 {{ c.expectedValue }}（{{ c.targetRev }}） · 关联问题 {{ c.linkedCaseCount }} 个 · 修订 v{{ c.revision }}
              · {{ c.superseded ? '已重开（已归并至活跃纠正）' : (c.closed ? '已完成' : '进行中') }} · 重开 {{ c.reopenCount }} 次
            </p>
            <p>
              当前页面：<b>{{ displayStateLabels[c.status.currentDisplay] }}</b> ·
              指定改版：<b>{{ displayStateLabels[c.status.targetDisplay] }}</b>（当前值 {{ c.status.latestValue ?? '未核' }}） ·
              渠道受理：<b>{{ submissionStateLabels[c.status.submission] }}</b>
            </p>
            <div class="case-actions">
              <button v-if="canCloseCorrection(c)" :disabled="busy" @click="closeCorrection(c.id)">
                人工确认完成此纠正
              </button>
              <button v-if="!c.closed" :disabled="busy" @click="updateCorrectionTarget(c)">
                按上方表单变更目标并重验
              </button>
            </div>
            <ul v-if="c.status.timeline.length">
              <li v-for="t in c.status.timeline" :key="t.evidenceId">
                {{ t.historyOnly ? '[仅历史] ' : '' }}{{ t.note }}
              </li>
            </ul>
          </article>
        </section>

        <section>
          <h3>登记核验回执 / 观察证据</h3>
          <div class="correction-form">
            <label>纠正事项
              <select v-model="selectedCorrectionId">
                <option v-for="c in board.corrections" :key="c.id" :value="c.id">{{ c.mapping }}/{{ c.slotKey }} ({{ c.goalKey }})</option>
              </select>
            </label>
            <label>类型
              <select v-model="evidenceKind">
                <option value="OBSERVATION">页面观察</option>
                <option value="ACCEPTED">渠道受理回执</option>
              </select>
            </label>
            <label>事件标识 <input v-model="evidenceEventKey" placeholder="obs-11 / acc-10" /></label>
            <label v-if="evidenceKind === 'OBSERVATION'">所见值 <input v-model="evidenceValue" /></label>
            <label>观察修订 <input v-model="evidenceRev" placeholder="V2" /></label>
            <label>关联操作号 <input v-model="evidenceOpRef" placeholder="change-1" /></label>
            <label>证据引用 <input v-model="evidenceRef" placeholder="shot/obs-11.png" /></label>
            <label>观察时间 (UTC ISO) <input v-model="evidenceObservedAt" /></label>
            <label>收到时间 (UTC ISO) <input v-model="evidenceReceivedAt" /></label>
            <button :disabled="busy || !selectedCorrectionId" @click="submitEvidence">提交核验证据</button>
          </div>

          <h3>按问题分别核实与结案</h3>
          <div class="correction-form">
            <label>问题
              <select v-model="reqCaseId">
                <option v-for="cs in board.cases" :key="cs.caseId" :value="cs.caseId">{{ cs.ticket }}</option>
              </select>
            </label>
            <label>必需项键 <input v-model="reqItemKey" /></label>
            <label>证明类型
              <select v-model="reqProofKind">
                <option v-for="(label, key) in proofKindLabels" :key="key" :value="key">{{ label }}</option>
              </select>
            </label>
            <button :disabled="busy || !reqCaseId" @click="attachRequirement">绑定必需证明项</button>
            <label>排除理由 <input v-model="excludeReason" /></label>
            <label>错发核实依据 <input v-model="misshipNote" /></label>
            <label>结案说明 <input v-model="closeReason" /></label>
            <label>残余风险（未解决停止时必填） <input v-model="residualRisk" placeholder="例如：渠道暂未放行改图" /></label>
            <label>复查条件（未解决停止时必填） <input v-model="reviewCondition" placeholder="例如：下周渠道审核恢复后复核" /></label>
          </div>

          <article v-for="cs in board.cases" :key="cs.caseId" class="correction-card">
            <strong>{{ cs.ticket }} · {{ cs.edition ? cs.edition + ' 款' : '款式待核' }}</strong>
            <p class="case-muted">
              沟通：{{ cs.communicationEnded ? '已结束' : '进行中' }} ·
              结案状态：<b>{{ cs.closed && cs.activeClosureResult ? closureResultLabels[cs.activeClosureResult] : '未结案' }}</b> ·
              重开 {{ cs.reopenCount }} 次
            </p>
            <ul>
              <li v-for="r in cs.requirements" :key="r.requirementId">
                <code>{{ r.itemKey }}</code>（{{ proofKindLabels[r.proofKind] }}）：
                <template v-if="r.storedStatus === 'EXCLUDED'">已排除（{{ r.excludedReason }}）</template>
                <template v-else-if="r.satisfied">已达标</template>
                <template v-else>待补：{{ r.pendingGap }}</template>
                <button v-if="r.proofKind === 'MISSHIP' && r.storedStatus === 'OPEN' && !cs.closed" :disabled="busy"
                        @click="verifyMisshipReq(cs.caseId, r.requirementId)">登记错发核实</button>
                <button v-if="r.storedStatus === 'OPEN' && !cs.closed" :disabled="busy"
                        @click="excludeReq(cs.caseId, r.requirementId)">按理由排除</button>
              </li>
            </ul>
            <p v-if="cs.eligibility.missingItems.length" class="case-muted">
              当前缺口：{{ cs.eligibility.missingItems.join('；') }}
            </p>
            <div v-if="!cs.closed" class="case-actions">
              <button v-if="cs.eligibility.canResolve" class="primary" :disabled="busy"
                      @click="closeCase(cs.caseId, 'RESOLVED')">人工结案（已解决）</button>
              <button v-if="cs.eligibility.canExclude" :disabled="busy"
                      @click="closeCase(cs.caseId, 'EXCLUDED')">人工结案（全部排除）</button>
              <button v-if="cs.eligibility.canStopUnresolved" :disabled="busy"
                      @click="closeCase(cs.caseId, 'UNRESOLVED_STOPPED')">人工结案（未解决止损）</button>
            </div>
            <p v-for="cl in cs.closures" :key="cl.closureId" class="case-muted">
              第 {{ cl.cycle }} 轮：{{ closureResultLabels[cl.result] }}（{{ staff[cl.actorId] || cl.actorId }} · {{ when(cl.closedAt) }}）
              <template v-if="cl.residualRisk"> · 残余风险：{{ cl.residualRisk }}</template>
              <template v-if="cl.reviewCondition"> · 复查条件：{{ cl.reviewCondition }}</template>
              <template v-if="cl.reopenedAt"> → 已重开（{{ when(cl.reopenedAt) }} · {{ cl.reopenReason }}）</template>
            </p>
          </article>
        </section>
      </div>
    </template>
  </section>
</template>
