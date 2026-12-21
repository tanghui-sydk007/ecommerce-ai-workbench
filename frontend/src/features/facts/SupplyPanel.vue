<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { period, rowLabel, validPeriod, type Change, type Scope } from './review'
import ImpactSummary from './ImpactSummary.vue'
import RowSource from './RowSource.vue'
import OffsetInput from './OffsetInput.vue'

const props = defineProps<Scope>()
const emit = defineEmits<{ save: [change: Change] }>()
const from = ref('2026-12-20T09:06:00+08:00')
const until = ref('')
const reason = ref('')
const withdraw = ref(false)
const lots = ref<string[]>([])
const options = computed(() => [...new Set(props.rows.flatMap(r => r.lot || []))])
const proofs = computed(() => props.rows.filter(r => r.lot && (withdraw.value || lots.value.includes(r.lot))))
const evidence = ref('')
const windowOk = computed(() => validPeriod(from.value, until.value))
const canSave = computed(() => !props.busy && evidence.value && (withdraw.value || lots.value.length) &&
  reason.value.trim() && windowOk.value)
watch(withdraw, () => { lots.value = [] })
watch(proofs, list => {
  if (!list.some(r => r.id === evidence.value)) evidence.value = list[0]?.id ?? ''
})
function save() {
  if (!canSave.value) return
  emit('save', {
    requestId: crypto.randomUUID(), version: props.state.supply.version, mapping: props.state.mapping,
    lots: withdraw.value ? [] : [...lots.value], from: from.value, until: until.value || null,
    evidenceId: evidence.value, reason: reason.value.trim(),
  })
}
</script>

<template>
  <form @submit.prevent="save">
    <h2>供货范围</h2>
    <fieldset :disabled="busy">
      <p>只记录有凭据的供货范围。多选代表可能混发，顾客已收到哪批要另查实证。</p>
      <label class="inline"><input v-model="withdraw" type="checkbox" />撤回此时段供货记录</label>
      <div v-if="!withdraw" class="inline">
        <span>可发批次</span>
        <label v-for="lot in options" :key="lot"><input v-model="lots" :value="lot" type="checkbox" />{{ lot }}</label>
      </div>
      <p v-if="!options.length" class="caution">请先导入带批次的同款资料。</p>
      <label>供货依据
        <select v-model="evidence" required aria-label="供货依据">
          <option v-if="!proofs.length" disabled value="">请先选择供货批次</option>
          <option v-for="r in proofs" :key="r.id" :value="r.id">{{ rowLabel(r) }}</option>
        </select>
      </label>
      <RowSource v-if="evidence" :id="evidence" :state="state" />
      <OffsetInput v-model="from" label="生效起点" />
      <OffsetInput v-model="until" label="结束时间" optional />
      <p v-if="!windowOk" class="caution">请填写有效的起止时间和偏移，结束须晚于起点。</p>
      <label>供货理由<textarea v-model="reason" required maxlength="500" rows="2" /></label>
      <div class="effect">
        <strong>{{ state.mapping }} · {{ withdraw ? '撤回供货' : lots.join('、') || '待指定批次' }}</strong>
        <p v-if="windowOk">{{ period({ from, until }) }}</p>
        <ImpactSummary v-if="windowOk" :state="state" :from="from" :until="until" />
        <p>仅变更重叠时段的现售范围，可能影响出稿与答复。已售实证和批准值不变。</p>
      </div>
      <button class="primary" :disabled="!canSave">确认供货</button>
    </fieldset>
  </form>
</template>
