<script setup lang="ts">
import { ref, shallowRef, watch } from 'vue'
import { when } from './cases'
import {
  closureResultLabels,
  displayStateLabels,
  proofKindLabels,
  type ClosureResult,
  type CorrectionBoard,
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

// Dispatch form
const mapping = ref('L-JP')
const slotKey = ref('image-2')
const goalKey = ref('thickness-max-35mm')
const expectedValue = ref('35 mm')
const targetRev = ref('V2')
const operationRef = ref('change-1')
const changedAt = ref('2026-12-12T01:00:00Z')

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

// Exclusion / closure inputs
const excludeReason = ref('第二单核实为错发，解除与错图纠正关联')
const closeReason = ref('核实证据齐全，经主责人确认结案')

async function refresh() {
  notice.value = ''
  const denom = String(comparableOrders.value ?? '').trim()
  const data = await props.load<CorrectionBoard>(['corrections'], undefined, denom ? { comparableOrders: denom } : undefined)
  if (!data) return
  board.value = data
  if (!selectedCorrectionId.value && data.corrections[0]) {
    selectedCorrectionId.value = data.corrections[0].id
  }
  if (!reqCaseId.value && data.cases[0]) {
    reqCaseId.value = data.cases[0].caseId
  }
}

async function dispatchCorrection() {
  if (props.busy) return
  const saved = await props.load(['corrections', 'dispatch'], {
    requestId: crypto.randomUUID(),
    mapping: mapping.value,
    slotKey: slotKey.value,
    goalKey: goalKey.value,
    expectedValue: expectedValue.value,
    targetRev: targetRev.value,
    operationRef: operationRef.value || null,
    changedAt: changedAt.value,
  })
  if (saved) {
    notice.value = '已派发或复用同一进行中的共享纠正事项。'
    await refresh()
  }
}

async function submitEvidence() {
  if (props.busy || !selectedCorrectionId.value || !evidenceEventKey.value.trim() || !evidenceRef.value.trim()) return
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
    observedAt: evidenceObservedAt.value,
    receivedAt: evidenceReceivedAt.value,
  })
  if (saved) {
    notice.value = '已按观察时间登记证据并重算受影响核验项。'
    await refresh()
  }
}

async function attachRequirement() {
  if (props.busy || !reqCaseId.value || !reqItemKey.value.trim()) return
  const needsCorr = reqProofKind.value === 'DISPLAY_CURRENT'
    || reqProofKind.value === 'DISPLAY_CHANGE'
    || reqProofKind.value === 'SUBMISSION'
  if (needsCorr && !selectedCorrectionId.value) return
  const saved = await props.load(['corrections', 'cases', reqCaseId.value, 'requirements'], {
    requestId: crypto.randomUUID(),
    itemKey: reqItemKey.value.trim(),
    proofKind: reqProofKind.value,
    required: true,
    correctionId: needsCorr ? selectedCorrectionId.value : null,
  })
  if (saved) {
    notice.value = '已为该问题绑定独立必需证明项。'
    await refresh()
  }
}

async function excludeReq(caseId: string, requirementId: string) {
  if (props.busy || !excludeReason.value.trim()) return
  const saved = await props.load(['corrections', 'cases', caseId, 'requirements', requirementId, 'exclude'], {
    requestId: crypto.randomUUID(),
    reason: excludeReason.value.trim(),
  })
  if (saved) {
    notice.value = '已按理由排除该问题的单项关联，不影响其他问题引用的共享纠正。'
    await refresh()
  }
}

async function closeCase(caseId: string, result: ClosureResult) {
  if (props.busy || !closeReason.value.trim()) return
  const saved = await props.load(['corrections', 'cases', caseId, 'close'], {
    requestId: crypto.randomUUID(),
    result,
    reason: closeReason.value.trim(),
  })
  if (saved) {
    notice.value = '已由当前获权人员显式结案。'
    await refresh()
  }
}

async function closeCorrection(correctionId: string) {
  if (props.busy || !closeReason.value.trim()) return
  const saved = await props.load(['corrections', correctionId, 'close'], {
    requestId: crypto.randomUUID(),
    result: 'RESOLVED',
    reason: closeReason.value.trim(),
  })
  if (saved) {
    notice.value = '共享纠正已显式确认完成。'
    await refresh()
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
        <button :disabled="busy" @click="refresh">刷新核验看板</button>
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
            <button class="primary" :disabled="busy" @click="dispatchCorrection">派发或复用共享纠正</button>
          </div>

          <h3>进行中与历史纠正（{{ board.corrections.length }}）</h3>
          <p v-if="!board.corrections.length" class="case-muted">暂无共享纠正事项。</p>
          <article v-for="c in board.corrections" :key="c.id" class="correction-card">
            <strong>{{ c.mapping }} · {{ c.slotKey }} · {{ c.goalKey }}</strong>
            <p class="case-muted">
              目标 {{ c.expectedValue }}（{{ c.targetRev }}） · 关联问题 {{ c.linkedCaseCount }} 个 · 修订 v{{ c.revision }}
              · {{ c.closed ? '已完成' : '进行中' }} · 重开 {{ c.reopenCount }} 次
            </p>
            <p>
              前台展示：<b>{{ displayStateLabels[c.status.targetDisplay] }}</b>（当前值 {{ c.status.latestValue ?? '未核' }}） ·
              渠道受理：<b>{{ c.status.submission }}</b>
            </p>
            <button v-if="!c.closed && c.status.changeVerified" :disabled="busy" @click="closeCorrection(c.id)">
              人工确认完成此纠正
            </button>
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
            </div>
            <p v-for="cl in cs.closures" :key="cl.closureId" class="case-muted">
              第 {{ cl.cycle }} 轮：{{ closureResultLabels[cl.result] }}（{{ staff[cl.actorId] || cl.actorId }} · {{ when(cl.closedAt) }}）
              <template v-if="cl.reopenedAt"> → 已重开（{{ when(cl.reopenedAt) }} · {{ cl.reopenReason }}）</template>
            </p>
          </article>
        </section>
      </div>
    </template>
  </section>
</template>
