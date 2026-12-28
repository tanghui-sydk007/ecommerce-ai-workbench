<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { ArrowLeft, ArrowRight } from '@element-plus/icons-vue'
import type { Task } from '../desk/model'
import DecisionPanel from './DecisionPanel.vue'
import DecisionRecord from './DecisionRecord.vue'
import SupplyPanel from './SupplyPanel.vue'
import LookupPanel from './LookupPanel.vue'
import RowSource from './RowSource.vue'
import { activeDecisions, author, period, time, type Change, type Lookup, type Result, type ReviewState } from './review'
import './review.css'

const props = defineProps<{
  task: Task, editable: boolean, busy: boolean, returnUrl: string, importsUrl: string,
  checking?: boolean, excluded?: ReadonlySet<string>,
  initialMapping?: string, showHistory?: boolean, owned?: boolean,
  load: (mapping?: string, change?: Change) => Promise<ReviewState | undefined>,
  lookup: (input: Lookup) => Promise<Result | undefined>,
}>()
const tabs = { decide: '逐项审定', supply: '供货范围', query: '依据试查', history: '变更记录' }
const tab = ref<keyof typeof tabs>(props.owned ? 'query' : props.showHistory ? 'history' : 'decide')
const lookupUse = ref<Lookup['use']>(props.owned ? 'OWNED' : 'CURRENT')
const proofId = ref('')
const state = shallowRef<ReviewState>()
const unavailable = ref(false)
const shopNotice = ref('')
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
let selection = props.initialMapping
// A sibling trace can be the first read to observe revocation. Dispose of the entire
// shop snapshot (including its other traces), so a later grant cannot reveal it.
watch(() => state.value && props.excluded?.has(state.value.mapping), denied => {
  if (denied) {
    proofId.value = ''
    state.value = undefined
    unavailable.value = true
  }
})

async function read(task: Task, preferred?: string) {
  selection = preferred
  unavailable.value = false
  status.value = ''
  shopNotice.value = ''
  const result = await props.load(preferred)
  if (task !== props.task || props.checking) return
  // A batch label can occur in both stores. Only the same authorized proof is reusable.
  if (!result?.proofs.some(p => p.mapping === result.mapping && p.id === proofId.value)) proofId.value = ''
  state.value = result
  if (result) selection = result.mapping
  unavailable.value = !result
  if (result && preferred && preferred !== result.mapping) {
    shopNotice.value = '原店铺已不可用，已切换至 ' + result.mapping + '。请重新核对店铺与实物证明。'
  }
}

watch([() => props.task, () => props.busy, () => props.checking], async ([task, busy, checking]) => {
  if (checking || loaded !== task) state.value = undefined
  if (busy || loaded === task) return
  loaded = task
  await read(task, selection)
}, { immediate: true })

function open(next: keyof typeof tabs) {
  tab.value = next
  status.value = ''
  if (root.value) root.value.scrollTop = 0
}

async function switchListing(event: Event) {
  if (props.busy) return
  const mapping = (event.target as HTMLSelectElement).value
  proofId.value = ''
  state.value = undefined
  await read(props.task, mapping)
  if (listing.value?.market === 'HISTORY' && tab.value === 'supply') open('decide')
}

async function save(change: Change) {
  if (!props.editable || props.busy || state.value?.mapping !== change.mapping) return
  status.value = ''
  const result = await props.load(change.mapping, change)
  if (!result) return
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
        <p v-if="shopNotice" role="status" class="caution">{{ shopNotice }}</p>
        <div class="tabs">
          <button v-for="(text, code) in tabs" v-show="code !== 'supply' || listing.market !== 'HISTORY'"
                  :key="code" :aria-pressed="tab === code" :disabled="busy" @click="open(code)">{{ text }}</button>
        </div>
        <p v-if="status" role="status" class="grant">{{ status }} · 可在变更记录中回看原文和理由。</p>
        <p v-if="!editable">仅供查看。请在原事项认领或由当前处理人转交，获权后再审定。</p>
        <p>适用时间含起点、不含终点，按填写的 UTC 偏移记录。批准新值后，现售范围仍须按供货凭据单独确认。</p>
        <div :key="revision" class="panels" :class="{ 'review-history': history }">
          <LookupPanel v-if="tab === 'query'" :state="state" :listing="listing" :rows="rows" :busy="busy"
                       :lookup="lookup" v-model:use="lookupUse" v-model:proof-id="proofId" />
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
