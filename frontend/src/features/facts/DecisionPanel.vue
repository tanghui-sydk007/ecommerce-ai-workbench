<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { field, level, normalized, original } from './imports'
import { actions, activeDecisions, period, purposes, rowLabel, validPeriod, type Action, type Change,
  type Part, type Purpose, type Scope } from './review'
import ImpactSummary from './ImpactSummary.vue'
import RowSource from './RowSource.vue'
import OffsetInput from './OffsetInput.vue'

const props = defineProps<Scope>()
const emit = defineEmits<{ save: [change: Change] }>()
const historical = props.listing.market === 'HISTORY'
const rowId = ref(props.rows[0]?.id ?? '')
const action = ref<Action>('APPROVE')
const part = ref<Part>('FULL')
const predecessorId = ref('')
const target = ref('')
const usage = ref<Purpose[]>(historical ? ['INTERNAL'] : ['CONTENT', 'ANSWER'])
const from = ref('2026-12-20T09:05:00+08:00')
const until = ref('')
const reason = ref('')
const base = computed(() => props.rows.find(r => r.id === rowId.value))
const correcting = computed(() => action.value === 'CORRECT')
const withdrawing = computed(() => action.value === 'SUSPEND' || action.value === 'REVOKE')
const linked = computed(() => correcting.value || withdrawing.value)
const options = computed(() => activeDecisions(props.state).filter(d => withdrawing.value || d.attribute === base.value?.attribute))
const previous = computed(() => linked.value ? options.value.find(d => d.id === predecessorId.value) : undefined)
const selected = computed(() => withdrawing.value ?
  props.state.imports.batches.flatMap(b => b.rows).find(r => r.id === previous.value?.rowId) : base.value)
const lot = computed(() => historical ? '' : linked.value ? previous.value?.lot ?? '' : base.value?.lot || target.value.trim())
const blocked = computed(() => !withdrawing.value && selected.value?.conflict && selected.value.actorId === props.state.actorId)
const incomplete = computed(() => {
  const row = selected.value
  if (!row || !['APPROVE', 'CORRECT'].includes(action.value)) return false
  return row.warning || !row.normalizedValue || (row.attribute === 'quantity' && (row.level !== 'box' || row.normalizedUnit !== '枚'))
})
const windowOk = computed(() => validPeriod(from.value, until.value))
const canSave = computed(() => !props.busy && selected.value && !blocked.value && !incomplete.value && (!linked.value || previous.value)
  && (historical || lot.value) && usage.value.length && reason.value.trim() && windowOk.value)

watch([action, rowId], () => {
  predecessorId.value = ''
  part.value = 'FULL'
  target.value = ''
  reason.value = ''
})
watch(previous, d => {
  if (!d) return
  part.value = d.part
  usage.value = [...new Set(d.grants.map(g => g.purpose))]
  from.value = d.grants[0]?.from ?? d.from
  until.value = d.grants[0]?.until ?? ''
})

function save() {
  if (!canSave.value || !selected.value) return
  emit('save', {
    requestId: crypto.randomUUID(), version: props.state.reviews.version, importVersion: props.state.imports.version,
    rowId: selected.value.id, mapping: props.state.mapping, lot: lot.value, action: action.value, part: part.value,
    purposes: [...usage.value], from: from.value, until: until.value || null, reason: reason.value.trim(),
    predecessorId: previous.value?.id ?? null,
  })
}
</script>

<template>
  <form @submit.prevent="save">
    <h2>逐项审定</h2>
    <fieldset :disabled="busy">
      <label>决定类型
        <select v-model="action" aria-label="决定类型">
          <option v-for="(text, code) in actions" :key="code" :value="code">{{ text }}</option>
        </select>
      </label>
      <label v-if="!withdrawing">候选行
        <select v-model="rowId" aria-label="候选行" required>
          <option v-for="r in rows" :key="r.id" :value="r.id">{{ rowLabel(r) }}</option>
        </select>
      </label>
      <p v-if="!rows.length && !withdrawing">暂无此商品的候选行。请返回资料核对，确认 SKU 和款式。</p>
      <label v-if="linked">关联决定
        <select v-model="predecessorId" aria-label="关联决定" required>
          <option value="" disabled>指定要变更的决定</option>
          <option v-for="d in options" :key="d.id" :value="d.id">决定 {{ d.version }} · {{ d.lot }} · {{ d.value }} {{ d.unit }}</option>
        </select>
      </label>
      <p v-if="linked && !options.length" class="caution">没有可变更的授权，请核对属性和店铺。</p>
      <template v-if="selected">
        <RowSource :state="state" :id="selected.id" />
        <p>{{ field(selected) }} · {{ level(selected) }} · {{ original(selected) }} → {{ normalized(selected) }} · {{ selected.qualifiers || '未注明限定条件' }}</p>
        <p v-if="selected.warning" class="caution">{{ selected.warning }}</p>
        <p v-else-if="incomplete" class="caution">未取得可批准的精确值或每盒枚数，请先补充资料。</p>
        <p v-if="blocked" class="caution">你是冲突资料的提交人。请返回原事项，转交给另一位获权审核人。</p>
        <p v-else-if="selected.conflict" class="caution">来源有分歧，请先在资料核对中比对原文。</p>
        <label v-if="!historical && !linked && !selected.lot">适用批次<input v-model="target" maxlength="64" required /></label>
        <label v-if="selected.attribute === 'thickness'">审批范围
          <select v-model="part" :disabled="withdrawing" aria-label="审批范围">
            <option value="FULL">整项核对</option><option value="MAX">仅上限，未确认端点</option>
          </select>
        </label>
      </template>
      <div class="inline">
        <span>用途</span>
        <label v-for="(name, key) in purposes" v-show="!historical || key === 'INTERNAL'" :key="key">
          <input v-model="usage" type="checkbox" :value="key" :disabled="historical" />{{ name }}
        </label>
      </div>
      <OffsetInput v-model="from" label="生效起点" />
      <OffsetInput v-model="until" label="结束时间" optional />
      <p v-if="!windowOk" class="caution">请填写有效的起止时间和偏移，结束须晚于起点。</p>
      <label>决定理由<textarea v-model="reason" required maxlength="500" rows="2" /></label>
      <div class="effect">
        <strong>{{ actions[action] }} · {{ state.mapping }} · {{ historical ? '历史款' : lot || '待指定批次' }} · {{ selected && field(selected) }}</strong>
        <p>{{ usage.map(p => purposes[p]).join('、') || '请选择用途' }} · {{ part === 'MAX' ? '仅上限，端点未批' : '整项' }}</p>
        <p v-if="windowOk">{{ period({ from, until }) }}</p>
        <ImpactSummary v-if="windowOk" :state="state" :from="from" :until="until" :attribute="selected?.attribute" />
        <p v-if="previous">原决定 {{ previous.version }} · {{ previous.value }} {{ previous.unit }} · {{ previous.reason }}</p>
        <p v-if="correcting">纠错只影响所选原决定的指定范围。换批请单独记录供货。</p>
      </div>
      <button class="primary" :disabled="!canSave">确认决定</button>
    </fieldset>
  </form>
</template>
