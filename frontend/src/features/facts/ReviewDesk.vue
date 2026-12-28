<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import { ArrowLeft, ArrowRight } from '@element-plus/icons-vue'
import type { Task } from '../desk/model'
import DecisionPanel from './DecisionPanel.vue'
import DecisionRecord from './DecisionRecord.vue'
import SupplyPanel from './SupplyPanel.vue'
import type { ReviewHistory } from './lookup'
import LookupPanel from './LookupPanel.vue'
import RowSource from './RowSource.vue'
import { activeDecisions, author, period, time, type Change, type Lookup, type Result, type ReviewState } from './review'
import './review.css'

const props = defineProps<{
  task: Task, editable: boolean, busy: boolean, returnUrl: string, importsUrl: string,
  checking?: boolean, excluded?: ReadonlySet<string>,
  entries: ReviewHistory, initialMapping?: string, showHistory?: boolean, owned?: boolean,
  load: (mapping?: string, change?: Change) => Promise<ReviewState | undefined>,
  lookup: (input: Lookup) => Promise<Result | undefined>,
}>()
const tabs = { decide: '逐项审定', supply: '供货范围', query: '依据试查', history: '变更记录' }
const choice = reactive(props.entries.open(props.initialMapping, props.owned))
const tab = ref<keyof typeof tabs>(choice.showQuery ? 'query' : props.showHistory ? 'history' : 'decide')
const state = shallowRef<ReviewState>()
const unavailable = ref(false)
const root = ref<HTMLElement>()
const status = ref('')
const listings = computed(() => state.value?.listings.filter(l => !props.excluded?.has(l.mapping)))
const listing = computed(() => listings.value?.find(l => l.mapping === state.value?.mapping))
const rows = computed(() => state.value?.imports.candidates.filter(r =>
  r.sku === listing.value?.sku && r.variant === listing.value?.variant) ?? [])
const history = computed(() => tab.value === 'history')
const decisions = computed(() => !state.value ? [] : history.value ? state.value.reviews.decisions : activeDecisions(state.value))
const windows = computed(() => history.value ? state.value?.supply.history : state.value?.supply.windows)
const revision = computed(() => [state.value?.actorId, state.value?.mapping, state.value?.imports.version,
  state.value?.reviews.version, state.value?.supply.version].join('/'))

let loaded: Task | undefined
onBeforeUnmount(() => { loaded = undefined })
// A sibling trace can be the first read to observe revocation. Dispose of the entire
// shop snapshot (including its other traces), so a later grant cannot reveal it.
watch(() => state.value && props.excluded?.has(state.value.mapping), denied => {
  if (denied) {
    choice.reconcile()
    state.value = undefined
    unavailable.value = true
  }
})

async function read(task: Task) {
  unavailable.value = false
  status.value = ''
  const result = await props.load(choice.mapping)
  if (task !== loaded || task !== props.task || props.checking) return
  choice.reconcile(result)
  state.value = result
  unavailable.value = !result
}

watch([() => props.task, () => props.busy, () => props.checking], async ([task, busy, checking]) => {
  if (checking || loaded !== task) state.value = undefined
  if (busy || loaded === task) return
  loaded = task
  await read(task)
}, { immediate: true })

function open(next: keyof typeof tabs) {
  tab.value = next
  choice.showQuery = next === 'query'
  status.value = ''
  if (root.value) root.value.scrollTop = 0
}

async function switchListing(event: Event) {
  if (props.busy) return
  const mapping = (event.target as HTMLSelectElement).value
  choice.select(mapping)
  state.value = undefined
  await read(props.task)
  if (listing.value?.market === 'HISTORY' && tab.value === 'supply') open('decide')
}

async function save(change: Change) {
  if (!props.editable || props.busy || state.value?.mapping !== change.mapping) return
  status.value = ''
  const result = await props.load(change.mapping, change)
  if (!result || loaded !== props.task) return
  choice.reconcile(result)
  state.value = result
  status.value = 'action' in change ? '已记录决定 ' + result.reviews.version : '已记录供货版本 ' + result.supply.version
  if (root.value) root.value.scrollTop = 0
}
</script>

<template>
  <main ref="root" class="fact-review">
    <div class="bounds">
      <header>
        <a :href="returnUrl"><ArrowLeft />返回原事项</a>
        <a :href="importsUrl">商品资料核对<ArrowRight /></a>
        <span>{{ task.id }} · {{ task.title }}</span>
      </header>
      <div class="title">
        <h1>审定与供货</h1>
        <label v-if="state">店铺映射
          <select :value="state.mapping" aria-label="店铺映射" :disabled="busy" @change="switchListing">
            <option v-for="l in listings" :key="l.mapping" :value="l.mapping">
              {{ l.mapping }} · {{ l.market }} · {{ l.sku }} · {{ l.variant }}
            </option>
          </select>
        </label>
      </div>
      <p v-if="unavailable" role="alert">未读到可用店铺，请刷新并核对当前授权。</p>
      <p v-else-if="!state" role="status">正在读取获权资料…</p>
      <p v-else-if="!listing">没有可用的店铺映射，请联系管理员补充授权。</p>
      <template v-else>
        <p v-if="choice.warning" role="alert" class="caution inline">
          {{ choice.warning }}当前店铺为 {{ state.mapping }}。
          <button v-if="tab === 'query'" type="button" :disabled="busy" @click="choice.warning = ''">确认查询条件</button>
        </p>
        <div class="tabs">
          <button v-for="(text, code) in tabs" v-show="code !== 'supply' || listing.market !== 'HISTORY'"
                  :key="code" :aria-pressed="tab === code" :disabled="busy" @click="open(code)">{{ text }}</button>
        </div>
        <p v-if="status" role="status" class="grant">{{ status }} · 可在变更记录中回看原文和理由。</p>
        <p v-if="!editable">仅供查看。请在原事项认领或由当前处理人转交，获权后再审定。</p>
        <p>适用时间含起点、不含终点，按填写的 UTC 偏移记录。批准新值后，现售范围仍须按供货凭据单独确认。</p>
        <div :key="revision" class="panels" :class="{ 'review-history': history }">
          <LookupPanel v-if="tab === 'query'" :state="state" :listing="listing" :rows="rows" :busy="busy"
                       :lookup="lookup" :choice="choice" />
          <template v-else>
            <DecisionPanel v-if="tab === 'decide' && editable" :state="state" :listing="listing" :rows="rows" :busy="busy" @save="save" />
            <SupplyPanel v-if="tab === 'supply' && editable" :state="state" :listing="listing" :rows="rows" :busy="busy" @save="save" />
            <div class="records" :class="{ wide: history || !editable }">
              <section>
                <h2>{{ history ? '供货记录' : '已知供货范围' }} · {{ state.mapping }}</h2>
                <p v-if="!windows?.length">暂无供货记录。</p>
                <div v-for="w in windows" :key="w.id + w.from" class="entry">
                  <strong>{{ w.lots.join('、') || '撤回供货' }}</strong>
                  <p>{{ period(w) }}</p>
                  <p>版本 {{ w.version }} · {{ author(state, w.actorId) }} · {{ time(w.at) }}</p>
                  <p>{{ w.reason }}</p>
                  <p v-if="!history && !w.active" class="caution">来源已失效，供货待核。</p>
                  <details><summary>查看供货依据</summary><RowSource :state="state" :id="w.evidenceId" /></details>
                </div>
              </section>
              <section>
                <h2>{{ history ? '决定记录' : '已批准范围' }} · {{ state.mapping }}</h2>
                <p v-if="!decisions.length">暂无{{ history ? '决定' : '可用授权' }}。</p>
                <DecisionRecord v-for="d in decisions" :key="d.id" :state="state" :item="d">
                  <slot name="trace" :decision="d" />
                </DecisionRecord>
              </section>
            </div>
          </template>
        </div>
      </template>
    </div>
  </main>
</template>
