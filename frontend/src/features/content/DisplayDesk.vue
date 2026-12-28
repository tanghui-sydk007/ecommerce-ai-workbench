<script setup lang="ts">
import { computed, watch, onUnmounted, ref, shallowRef } from 'vue'
import type { Task } from '../desk/model'
import DisplayForm from './DisplayForm.vue'
import { deliveries, kinds, methods, place, purposes, ranges, statuses,
  type DisplayResource, type DisplayState, type Input, type Target } from './display'

const props = defineProps<{
  task: Task, editable: boolean, busy: boolean, initial: string, load: DisplayResource,
  observationUrl?: string, focused?: boolean, focusId?: string, suggestion?: Target | null,
}>()
const emit = defineEmits<{ shop: [mapping: string], visible: [mappings: string[]] }>()
const state = shallowRef<DisplayState>()
const selected = ref('')
const mapping = ref(props.initial)
const editing = ref<'CREATE' | 'RECORD'>()
const notice = ref('')
const pending = ref(false)
const busy = computed(() => pending.value || props.busy)
// A ticket points to one exact location. Never substitute another item if it disappeared.
const locations = computed(() => (state.value?.items ?? []).filter(i => {
  if (!props.focused) return true
  if (props.focusId) return i.id === props.focusId
  const t = props.suggestion
  const p = i.target.location
  return t && !i.until && i.target.locale === t.locale && p.kind === t.location.kind &&
    p.slot === t.location.slot && p.region === t.location.region
}))
const item = computed(() => locations.value.find(i => i.id === selected.value))
const canRegister = computed(() => props.focused && props.suggestion && !props.focusId &&
  !locations.value.some(i => i.target.expected === props.suggestion?.expected ||
    (i.target.goal === 'CURRENT' && i.target.revision === props.suggestion?.revision)))
const shop = computed(() => state.value?.coverage.find(c => c.listing.mapping === mapping.value)?.listing)
const result = computed(() => item.value?.finding)
const target = computed(() => item.value?.target)
const steps = computed(() => item.value?.history.slice().reverse() ?? [])
const citation = computed(() => {
  const reference = item.value?.observationRef
  if (!reference || item.value?.until || !props.observationUrl) return
  const link = new URL(location.pathname, location.origin)
  link.search = '?demo=1'
  link.hash = props.observationUrl + '&' + new URLSearchParams({ mapping: mapping.value, observation: reference })
  return link.href
})

async function copyLink() {
  const href = citation.value
  if (!href) return
  try {
    await navigator.clipboard.writeText(href)
    if (href === citation.value) notice.value = '已复制售后链接。接手人打开时需核对权限及最新实见。'
  } catch {
    if (href === citation.value) notice.value = '未能自动复制，请在「查看售后引用」上复制链接地址。'
  }
}
let turn = 0

async function refresh(next: string, input?: Input) {
  if (pending.value || (input && !props.editable)) return
  const id = ++turn
  pending.value = true
  notice.value = ''
  const change = input && state.value && { ...input, requestId: crypto.randomUUID(), version: state.value.version, mapping: next }
  if (!input) {
    state.value = undefined
    editing.value = undefined
  }
  mapping.value = next
  emit('shop', next)
  try {
    const response = await props.load(props.task, next, change)
    if (turn !== id) return
    // A replay acknowledges the original request. Refresh before showing today's verdict.
    const data = change && response?.duplicate ? await props.load(props.task, next) : response
    if (turn !== id) return
    if (!data || data.mapping !== next || !data.coverage.some(c => c.listing.mapping === next)) {
      state.value = undefined
      return
    }
    state.value = data
    emit('visible', data.coverage.map(row => row.listing.mapping))
    if (change?.action === 'CREATE') selected.value = change.requestId
    if (!item.value) selected.value = locations.value.at(-1)?.id ?? ''
    editing.value = undefined
    if (change) notice.value = response?.duplicate ? '相同证据已登记，保留首次收件时间。' : steps.value[0]?.note ?? '已保存'
  } finally {
    if (turn === id) pending.value = false
  }
}

let loaded: Task | undefined
watch([() => props.task, () => props.busy], ([task, waiting]) => {
  if (loaded === task) return
  if (loaded) {
    ++turn
    state.value = undefined
    pending.value = false
    loaded = undefined
  }
  if (!waiting) {
    loaded = task
    void refresh(mapping.value)
  }
}, { immediate: true })
onUnmounted(() => { ++turn })
</script>

<template>
  <div class="display">
    <div class="heading group">
      <h1>页面与素材核验</h1>
      <button class="outline" :disabled="busy || !!editing" @click="refresh(mapping)">重新读取</button>
    </div>
    <p class="muted">仅核对合成资料。受理回执只说明操作结果，页面证据只说明该位置在观察时的内容。</p>
    <p v-if="!state && !pending" role="alert">未读到最新记录，请核对授权并重新读取。写入结果未知时先查历史。</p>
    <p v-if="pending" role="status">正在核对授权与记录…</p>
    <template v-if="state && shop">
      <div v-if="!focused" class="shops" aria-label="获权店铺核验范围">
        <button v-for="row in state.coverage" :key="row.listing.mapping" type="button"
                :aria-pressed="row.listing.mapping === mapping" :disabled="busy || !!editing"
                @click="refresh(row.listing.mapping)">
          <strong>{{ row.listing.mapping }} · {{ row.listing.market }} · {{ row.listing.variant }}</strong>
          <span>{{ row.listing.sku }}</span>
          <span v-if="row.missing + row.mismatch + row.match + row.pending">
            不符 {{ row.mismatch }} · 相符 {{ row.match }} · 待核 {{ row.pending }} · 未提供 {{ row.missing }}
          </span>
          <span v-else>未登记核验范围</span>
        </button>
      </div>
      <p v-else-if="focusId && !item" role="alert">原核验位置不可用，请回原工单核对。</p>
      <p v-else-if="suggestion">{{ shop.mapping }} · {{ shop.variant }} · {{ suggestion.basis }} {{ suggestion.expected }}</p>
      <p v-else role="alert">尚无可采用的本站供货依据，请先核对审定与供货。</p>
      <p v-if="focused && suggestion && target && target.expected !== suggestion.expected" role="alert" class="caution">
        当前记录的原目标与现售上限不同。工单按核实的供货依据比较实见，请核对修订和观察时间。
      </p>
      <div class="group picker">
        <label v-if="locations.length">核验位置
          <select v-model="selected" aria-label="核验位置" :disabled="busy || !!editing" @change="notice = ''">
            <option v-for="i in locations" :key="i.id" :value="i.id">
              {{ place(i.target.location) }} · {{ i.target.locale }} · {{ i.target.revision }} ·
              {{ purposes[i.target.goal] }}{{ i.until ? '（历史）' : '' }}
            </option>
          </select>
        </label>
        <button v-if="editable && canRegister" class="outline"
                :disabled="busy || !!editing" @click="editing = 'CREATE'">按供货登记图二</button>
        <button v-if="editable && !focused" class="outline" :disabled="busy || !!editing" @click="editing = 'CREATE'; notice = ''">新增核验位置</button>
      </div>
      <p v-if="!item && !editing && !focused" class="paste">本站未登记核验位置。先按获准依据列出应查范围，缺少原件的位置会单独标出。</p>
      <p v-if="notice" role="status" class="paste">{{ notice }}</p>
      <div class="columns" :class="{ starting: !item || editing === 'CREATE' }">
        <div v-if="item && target && result && editing !== 'CREATE'" class="right">
          <section class="reading">
            <div class="group">
              <h2>{{ target.location.slot }} · {{ target.revision }}</h2>
              <span class="pill">{{ item.until ? '历史修订' : result.closed ? '已完成' : result.eligible ? '可完成核验' : '待核验' }}</span>
              <span v-if="result.reopened" class="pill pending">重开 {{ result.reopened }} 次</span>
            </div>
            <p>{{ place(target.location) }} · {{ target.locale }} · {{ purposes[target.goal] }}</p>
            <p>应显示 <strong>{{ target.expected }}</strong>　依据 {{ target.basis }}</p>
            <p v-if="target.operation" class="muted">操作 {{ target.operation }} · {{ target.changedAt }}
              <span v-if="item.until"> 至 {{ item.until }}（不含）</span>
            </p>
            <div class="outcomes">
              <div>
                <span>交付与提交</span>
                <strong data-testid="receipt">{{ deliveries[result.delivery] }}</strong>
                <small>{{ result.receiptAt || '暂无可确认的凭据' }}</small>
              </div>
              <div :class="{ danger: ['MISMATCH', 'CONFLICT'].includes(result.display) }">
                <span>{{ target.goal === 'CURRENT' ? '实际展示' : '指定修订展示' }}</span>
                <strong data-testid="display">{{ statuses[result.display] }}</strong>
                <small v-if="result.missing">尚未提供有效观察</small>
                <small v-else-if="result.display === 'UNVERIFIED'">需可识别本次修订的证据</small>
              </div>
            </div>
            <p data-testid="current">时段内现状 · {{ statuses[result.current] }} {{ result.value }}
              <span v-if="result.asOf" class="muted">截至 {{ result.asOf }}</span>
            </p>
            <div v-if="citation && !editing" class="group">
              <button class="outline" :disabled="busy" @click="copyLink">复制售后链接</button>
              <a :href="citation">查看售后引用</a>
              <span class="muted">只读本次实见，打开时重新验权。</span>
            </div>
            <div v-if="editable && !editing" class="group">
              <button class="primary" :disabled="busy" @click="editing = 'RECORD'; notice = ''">登记证据</button>
              <button v-if="!item.until && !result.closed" class="outline" :disabled="busy || !result.eligible"
                      @click="refresh(mapping, { action: 'CLOSE', targetId: item.id })">完成位置核验</button>
            </div>
            <p v-if="state.caseReviewTargets?.includes(item.id)" class="muted">
              如有工单依赖此位置，仅重开结案依据被推翻的工单。沟通记录和稿件不变。
            </p>
            <p v-else class="muted">登记后复核本位置。若新证据推翻已完成的核验，该位置会重开。</p>
          </section>
        </div>
        <DisplayForm v-if="editing && editable" :suggestion="editing === 'CREATE' ? suggestion : null" :shop="shop" :item="editing === 'RECORD' ? item : undefined"
                     :busy="busy" @save="refresh(mapping, $event)" @cancel="editing = undefined" />
        <section v-else-if="item" class="timeline">
          <h2>核验历史 · {{ steps.length }}</h2>
          <details v-for="step in steps" :key="step.version" :open="step === steps[0]">
            <summary>{{ step.version }} · {{ step.note }}</summary>
            <template v-if="step.evidence">
              <p>{{ kinds[step.evidence.kind] }} · {{ methods[step.evidence.method] }} · {{ step.evidence.value }}</p>
              <p>来源 {{ step.evidence.source || '缺失' }} · {{ step.evidence.event }} · {{ step.evidence.sourceRevision }}</p>
              <p>原件 {{ step.evidence.reference || '缺失' }}</p>
              <p>{{ step.evidence.mapping }} · {{ step.evidence.market }} · {{ step.evidence.locale }}
                · {{ step.evidence.sku }} · {{ step.evidence.variant }}</p>
              <p v-if="step.evidence.location">{{ place(step.evidence.location) }}
                {{ step.evidence.coverage && ranges[step.evidence.coverage] }}</p>
              <p>修订 {{ step.evidence.observedRevision || '无法指认' }} · 操作 {{ step.evidence.operation || '无关联' }}</p>
              <p>观察 {{ step.evidence.observedAt || '未提供' }}<br>收件 {{ step.evidence.receivedAt }}</p>
            </template>
            <p>记录人 {{ state.staff[step.actor] || '授权人员' }} · 入库 {{ step.recordedAt }}</p>
            <p>按当前规则复算至此 · {{ deliveries[step.after.delivery] }} · 展示{{ statuses[step.after.display] }}
              · 重开 {{ step.after.reopened }} 次</p>
          </details>
        </section>
      </div>
    </template>
  </div>
</template>

<style scoped>
.display, .shops, .outcomes, :deep(.pair) {
  display: grid; gap: 14px; min-width: 0; grid-template-columns: minmax(0,1fr);
}
.shops { grid-template-columns: repeat(auto-fit,minmax(min(210px,100%),1fr)); gap: 8px; }
.shops button, .capture, .outcomes > div {
  display: grid; gap: 6px; border-radius: 10px; border: 1px solid var(--line); padding: 14px;
  font-size: 13px; text-align: left; min-width: 0;
}
.shops button[aria-pressed=true] { border-color: var(--brand); color: #06574e; background: var(--wash); }
.shops button:hover, .outcomes > div { background: #f4f8f9; }
.outcomes strong { font-size: 19px; }
.outcomes small { font-size: 12px; }
.outcomes .danger { background: #fff0e9; color: #942c13; }
.picker label { flex: 1 1 300px; }
.reading { font-size: 14px; }
.timeline details { border-top: 1px solid var(--line); padding-top: 12px; }
.timeline summary { font-size: 14px; }
.columns { grid-template-columns: minmax(0,1fr) minmax(0,1fr); }
.columns.starting { grid-template-columns: minmax(0,740px); }
.capture { gap: 14px; }
:deep(.wide) { grid-column: 1 / -1; }
:deep(input:not([type=checkbox])) {
  width: 100%; min-width: 0; padding: 8px; border-radius: 7px; border: 1px solid #c2d3d6; font: inherit;
}
:deep(input:focus-visible) { outline: 2px solid var(--brand); outline-offset: 2px; }
@media (min-width: 600px) {
  .outcomes, :deep(.pair) { grid-template-columns: repeat(2,minmax(0,1fr)); }
}
@media (max-width: 960px) {
  .columns { grid-template-columns: minmax(0,1fr); }
}
</style>
