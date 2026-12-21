<script setup lang="ts">
import { computed, nextTick, ref, shallowRef, watch } from 'vue'
import { ArrowLeft, ArrowRight, Document, Plus } from '@element-plus/icons-vue'
import type { Task } from '../desk/model'
import ImportEditor from './ImportEditor.vue'
import { field, level, normalized, original, outcomes, type Ledger, type Outcome, type Row, type Submission } from './imports'

const props = defineProps<{
  task: Task, editable: boolean, busy: boolean, returnUrl: string, reviewUrl: string,
  load: (input?: Submission) => Promise<Ledger | undefined>,
}>()

const ledger = shallowRef<Ledger>()
const editing = shallowRef<{ version: number, retry?: Row }>()
const batchId = ref('')
const currentOnly = ref(false)
const filter = ref<Outcome | 'ALL'>('ALL')
const selected = ref('')
const message = ref('')
const root = ref<HTMLElement>()
const panel = ref<HTMLElement>()
const batches = computed(() => ledger.value?.batches ?? [])
const batch = computed(() => batches.value.find(b => b.id === batchId.value) ?? batches.value[0])
const candidates = computed(() => ledger.value?.candidates ?? [])
const rows = computed(() => currentOnly.value ? candidates.value : batch.value?.rows ?? [])
const list = computed(() => rows.value.filter(row => filter.value === 'ALL' || filter.value === row.outcome))
const row = computed(() => list.value.find(item => item.id === selected.value) ?? list.value[0])
const source = computed(() => batches.value.find(b => b.id === row.value?.batchId))
const origins = computed(() => new Map(batches.value.flatMap(b => b.rows.map(r => [r.id, b] as const))))
const comparisons = computed(() => {
  const item = row.value
  if (!item?.conflict) return []
  return candidates.value.filter(other => other.id !== item.id && other.conflict &&
    other.sku === item.sku && other.variant === item.variant && other.lot === item.lot &&
    other.attribute === item.attribute && other.level === item.level && other.normalizedUnit === item.normalizedUnit)
})
const date = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })

// The session refreshes the authorized task on focus and navigation.
// Read the import ledger once for each fresh task, after its desk request settles.
let loaded: Task | undefined
watch([() => props.task, () => props.busy], async ([task, busy]) => {
  if (busy || loaded === task) return
  loaded = task
  const result = await props.load()
  if (!result || task !== props.task) return
  if (!ledger.value && props.editable && !result.batches.length) editing.value = { version: result.version }
  ledger.value = result
  if (!batches.value.some(b => b.id === batchId.value)) batchId.value = batch.value?.id ?? ''
  if (editing.value?.retry && !origins.value.has(editing.value.retry.id)) editing.value = undefined
}, { immediate: true })

function show(current: boolean, id = '') {
  currentOnly.value = current
  filter.value = 'ALL'
  selected.value = id
}

function locate(id: string) {
  const origin = origins.value.get(id)
  if (!origin) return
  batchId.value = origin.id
  show(false, id)
  nextTick(() => root.value?.querySelector<HTMLElement>('.records [aria-current=true]')?.focus())
}

function select(item: Row) {
  selected.value = item.id
  if (window.matchMedia?.('(max-width: 860px)').matches) {
    nextTick(() => panel.value?.scrollIntoView({ block: 'start' }))
  }
}

function edit(target?: Row) {
  if (!props.editable || !ledger.value) return
  editing.value = { version: ledger.value.version, retry: target }
  message.value = ''
  if (root.value) root.value.scrollTop = 0
}

async function submit(input: Submission) {
  if (props.busy || !props.editable || ledger.value?.version !== input.version) return
  const result = await props.load(input)
  if (!result) return
  ledger.value = result
  batchId.value = result.batches[0]?.id ?? ''
  editing.value = undefined
  show(false)
  message.value = '已记录第 ' + result.version + ' 批资料'
  if (root.value) root.value.scrollTop = 0
}
</script>

<template>
  <main ref="root" class="facts">
    <div class="sheet">
      <header>
        <a :href="returnUrl"><ArrowLeft />返回原事项</a>
        <a :href="reviewUrl">审定与供货<ArrowRight /></a>
        <span>{{ task.id }} · {{ task.title }}</span>
      </header>
      <div class="heading">
        <div>
          <h1>商品资料核对</h1>
          <p>固定提取与人工录入均保留原文。候选需另行审定，文件中的“已审核”不生效。</p>
        </div>
        <button v-if="editable && ledger && !editing" class="primary" :disabled="busy" @click="edit()">
          <Plus />导入资料
        </button>
      </div>
      <p v-if="!ledger" role="status">正在读取资料…</p>
      <ImportEditor v-else-if="editable && editing" :version="ledger.version" :retry="editing.retry"
                    :busy="busy" :can-cancel="!!batches.length || editing.version !== ledger.version" @cancel="editing = undefined" @submit="submit" />
      <template v-else>
        <p v-if="!editable" class="info">仅供查看。当前处理人可导入或更正资料。</p>
        <p v-if="message" role="status" class="success">{{ message }}</p>
        <div v-if="batches.length" class="records">
          <div class="tabs">
            <button :aria-pressed="!currentOnly" @click="show(false)">导入明细</button>
            <button :aria-pressed="currentOnly" @click="show(true)">当前候选 {{ candidates.length }}</button>
            <select v-if="!currentOnly" v-model="batchId" aria-label="导入批次" @change="show(false)">
              <option v-for="item in batches" :key="item.id" :value="item.id">
                第 {{ item.version }} 批 · {{ item.fileName }}
              </option>
            </select>
          </div>
          <div v-if="!currentOnly" class="counts">
            <button :aria-pressed="filter === 'ALL'" @click="filter = 'ALL'">全部 {{ rows.length }}</button>
            <button v-for="(label, code) in outcomes" :key="code" :aria-pressed="filter === code" @click="filter = code">
              {{ label }} {{ rows.filter(item => item.outcome === code).length }}
            </button>
          </div>
          <p v-else class="hint">跨批次查看每条来源的最新有效修订。相同口径的数值有分歧时，请核对各份原文。</p>
          <div v-if="row" class="comparison">
            <div class="lines" aria-label="资料行">
              <button v-for="item in list" :key="item.id" :aria-current="item.id === row.id" :data-line="item.line"
                      @click="select(item)">
                <span class="line-title">
                  <strong>第 {{ item.line }} 行 · {{ field(item) }}</strong>
                  <b :class="{ warn: item.outcome !== 'VALID' || item.conflict || item.warning }">
                    {{ item.conflict ? '冲突待核' : item.warning && item.outcome === 'VALID' ? '待核' : outcomes[item.outcome] }}
                  </b>
                </span>
                <span>{{ item.sku || '待匹配' }} · {{ item.variant || '款式待核' }} · {{ item.lot || '批次待核' }}</span>
                <span class="value">{{ original(item) }} → {{ normalized(item) }}</span>
              </button>
            </div>

            <section ref="panel" class="reading" aria-label="行与原文对照">
              <div class="line-title">
                <h2>{{ field(row) }} · {{ level(row) }}</h2>
                <b>{{ outcomes[row.outcome] }}{{ row.outcome === 'VALID' && !row.active ? ' · 历史版本' : '' }}</b>
              </div>
              <p v-if="row.conflict" class="warning">冲突待核 · 相同范围存在不同数值，不能据此确定答复。</p>
              <p v-if="row.warning || row.error" class="warning">{{ row.error || row.warning }}</p>
              <div class="values">
                <div>原始值<strong>{{ original(row) }}</strong></div>
                <ArrowRight />
                <div>精确值<strong>{{ normalized(row) }}</strong></div>
              </div>
              <dl>
                <dt>记录编号</dt><dd>{{ row.recordKey || '缺失' }}</dd>
                <dt>商品与批次</dt><dd>{{ row.sku || '待匹配' }} · {{ row.variant || '款式待核' }} · {{ row.lot || '批次待核' }}</dd>
                <dt>限定条件</dt><dd>{{ row.qualifiers || '未提供' }}</dd>
              </dl>
              <div class="proof">
                <h3><Document />原文 · 第 {{ row.line }} 行</h3>
                <p v-if="source">第 {{ source.version }} 批 · {{ source.fileName }} · {{ date.format(new Date(source.at)) }}</p>
                <p v-if="row.sourceVersion">来源 v{{ row.sourceVersion }} <span v-if="row.evidenceRevision">· 依据修订 {{ row.evidenceRevision }}</span></p>
                <pre>{{ row.raw }}</pre>
              </div>
              <div v-if="comparisons.length" class="related">
                <h3>同一范围的其他依据</h3>
                <button v-for="other in comparisons" :key="other.id" @click="locate(other.id)">
                  {{ other.recordKey }} · {{ normalized(other) }}<ArrowRight />
                </button>
              </div>
              <div class="options">
                <button v-if="currentOnly" @click="locate(row.id)">定位原行</button>
                <button v-if="row.previousId && origins.has(row.previousId)" @click="locate(row.previousId)">查看上一修订</button>
                <button v-if="row.duplicateOf && origins.has(row.duplicateOf)" @click="locate(row.duplicateOf)">查看重复来源</button>
                <button v-if="editable && row.current" class="primary" :disabled="busy" @click="edit(row)">
                  {{ row.outcome === 'UNMATCHED' ? '补匹配' : row.outcome === 'FAILED' ? '补交此行' : '更正此行' }}
                </button>
              </div>
            </section>
          </div>
          <p v-else class="empty">没有符合条件的记录</p>
        </div>
        <p v-else class="empty">暂无导入记录</p>
      </template>
    </div>
  </main>
</template>

<style scoped>
.facts { overflow-y: auto; min-width: 0; padding: 24px clamp(24px,3.5vw,60px); overflow-wrap: anywhere; }
.sheet { max-width: 1160px; margin: auto; display: grid; grid-template-columns: minmax(0,1fr); gap: 20px; }
header, .heading, .tabs, .options, .counts, .line-title, .proof h3 { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
header, p, dl { font-size: 13px; color: var(--secondary); }
header a, .options button:not(.primary) { color: var(--brand); font-weight: 600; }
.heading, .line-title { justify-content: space-between; }
.heading h1 { font-size: clamp(22px,2vw,28px); margin-bottom: 4px; }
.info, .success, .warning { padding: 10px 14px; background: #f2f6fa; border-radius: 8px; }
.success { color: #06574e; background: var(--wash); }
.warning, .warn { color: #8a420a; background: #fff4df; }
.tabs { border-bottom: 1px solid var(--line); gap: 20px; }
.tabs button { border-bottom: 2px solid transparent; color: var(--secondary); font-size: 15px; padding: 14px 0; }
.tabs button[aria-pressed=true] { color: var(--brand); border-color: currentColor; font-weight: 600; }
.tabs select { margin-left: auto; border: 1px solid #c9d7da; border-radius: 7px; padding: 8px; background: white; font: inherit; color: inherit; min-width: 0; max-width: 50%; }
.counts, .hint { margin: 16px 0; }
.counts { gap: 8px; }
.counts button, .line-title b { border-radius: 6px; padding: 5px 10px; font-size: 13px; }
.counts button { background: #f3f6f7; color: var(--secondary); }
.counts button[aria-pressed=true] { background: var(--wash); color: var(--brand); font-weight: 600; }
.comparison { display: grid; grid-template-columns: minmax(265px, .8fr) minmax(0,1.4fr); gap: 22px; align-items: start; }
.lines { max-height: min(64dvh, 760px); overflow-y: auto; }
.lines button { display: grid; width: 100%; padding: 14px; gap: 6px; text-align: left; border-radius: 10px; border: 1px solid transparent; }
.lines button:hover { background: #f5f8f8; }
.lines button[aria-current=true] { background: #edf8f5; border-color: #94d1c4; }
.line-title b { padding: 3px 8px; font-size: 12px; }
.line-title b:not(.warn) { background: var(--wash); color: var(--brand); }
.lines button > span:not(.line-title) { font-size: 13px; color: var(--secondary); }
.lines .value, .values { font-variant-numeric: tabular-nums; }
.reading { display: grid; gap: 14px; min-width: 0; padding: clamp(16px,2vw,28px); border-radius: 12px; border: 1px solid var(--line); }
.values { display: grid; align-items: center; grid-template-columns: minmax(0,1fr) auto minmax(0,1fr); gap: 12px; color: var(--secondary); font-size: 13px; padding: 16px; background: #f4f8f8; border-radius: 8px; }
.values strong { display: block; font-size: clamp(18px,1.7vw,24px); color: #172c32; }
.values > div:last-child strong { color: var(--brand); }
dl { margin: 0; display: grid; grid-template-columns: auto 1fr; gap: 9px 20px; }
dd { margin: 0; color: #172c32; }
.proof p { margin-top: 6px; }
pre { margin: 12px 0 0; padding: 14px; white-space: pre-wrap; background: #f7f9fa; border-left: 3px solid #78afa7; font: 13px/1.65 ui-monospace, monospace; }
.related button { color: var(--brand); margin: 8px 12px 0 0; }
.related svg { width: 13px; }
.options { gap: 16px; }
.options .primary { margin-left: auto; }
@media (max-width: 860px) {
  .facts { padding: 16px; }
  .sheet { gap: 15px; }
  .tabs { gap: 0 18px; padding-bottom: 10px; }
  .tabs select { max-width: 100%; margin: 8px 0 0; width: 100%; }
  .comparison { grid-template-columns: minmax(0,1fr); gap: 12px; }
  .lines { max-height: 32dvh; }
  .lines button { padding: 10px; gap: 3px; }
  .reading { scroll-margin: 10px; }
}
</style>
