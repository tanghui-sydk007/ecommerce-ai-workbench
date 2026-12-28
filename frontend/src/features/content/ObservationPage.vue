<script setup lang="ts">
import { onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { ArrowLeft } from '@element-plus/icons-vue'
import type { Task } from '../desk/model'
import { methods, place, purposes, ranges, statuses, type Observation } from './display'
import './content.css'

const props = defineProps<{
  task: Task, mapping?: string, reference?: string, busy: boolean, returnUrl: string, caseUrl?: string,
  load: (mapping: string, reference: string) => Promise<Observation | undefined>,
}>()
const record = shallowRef<Observation>()
const pending = ref(false)
let turn = 0
async function refresh() {
  const id = ++turn
  const { mapping, reference } = props
  record.value = undefined
  pending.value = !!(mapping && reference)
  if (!mapping || !reference) return
  try {
    const next = await props.load(mapping, reference)
    if (turn === id && next?.reference === reference && next.listing.mapping === mapping) record.value = next
  } finally {
    if (turn === id) pending.value = false
  }
}

function resume(event: PageTransitionEvent) {
  if (event.persisted) void refresh()
}
// Hash navigation refreshes the session first. Do not cancel that grant check with our own GET.
let queued = false
watch([() => props.task, () => props.mapping, () => props.reference], () => {
  ++turn
  record.value = undefined
  pending.value = queued = props.busy
  if (!queued) void refresh()
}, { immediate: true })
watch(() => props.busy, busy => {
  if (queued && !busy) {
    queued = false
    void refresh()
  }
})
onMounted(() => window.addEventListener('pageshow', resume))
onUnmounted(() => {
  ++turn
  window.removeEventListener('pageshow', resume)
})
</script>

<template>
  <main class="content-desk">
    <div class="bounds citation">
      <header class="group">
        <a v-if="caseUrl" :href="caseUrl"><ArrowLeft />返回原工单</a>
        <a :href="returnUrl"><ArrowLeft />返回商品事项</a>
        <span>{{ task.id }} · 售后引用</span>
      </header>
      <div class="group heading">
        <h1>页面实见</h1>
        <button class="outline" :disabled="busy || pending" @click="refresh">重新核对</button>
      </div>
      <p v-if="pending" role="status">正在核对权限和当前实见…</p>
      <p v-else-if="!record" role="alert" class="caution">引用不可用。请核对资料权限，或向商品同事索取最新实见。</p>
      <section v-else>
        <div class="group">
          <h2>{{ record.listing.mapping }} · {{ record.listing.sku }} {{ record.listing.variant }}</h2>
          <span class="muted">{{ record.locale }} · 记录 v{{ record.version }}</span>
        </div>
        <p>{{ place(record.location) }} · {{ methods[record.method] }} · {{ ranges[record.coverage] }}</p>
        <div class="group paste">
          <strong data-testid="observed-value">{{ record.value }}</strong>
          <span class="pill" :class="{ blocked: record.current === 'MISMATCH' }">现状{{ statuses[record.current] }}</span>
          <span class="muted">登记的预期值　{{ record.expected }}</span>
        </div>
        <dl>
          <dt>观察时间</dt><dd>{{ record.observedAt }}</dd>
          <dt>收件时间</dt><dd>{{ record.receivedAt }}</dd>
          <dt>来源修订</dt><dd>{{ record.sourceRevision }}</dd>
          <dt>实见修订</dt><dd>{{ record.observedRevision || '无法识别' }}</dd>
          <dt>核验目标</dt><dd>{{ record.targetRevision }} · {{ purposes[record.goal] }}</dd>
          <template v-if="record.goal !== 'CURRENT'">
            <dt>指定修订</dt><dd>{{ statuses[record.display] }}</dd>
          </template>
        </dl>
        <p class="caution">仅说明该位置在观察时的内容。不能据此认定购买时所见、渠道受理或售后已结案。使用前请重新核对。</p>
      </section>
    </div>
  </main>
</template>

<style scoped>
.content-desk .citation { max-width: 760px; }
.citation .paste { display: flex; }
.citation strong { font-size: 22px; }
dl { display: grid; grid-template-columns: max-content minmax(0,1fr); gap: 10px 24px; margin: 0; }
dt { color: var(--secondary); }
dd { margin: 0; }
</style>
