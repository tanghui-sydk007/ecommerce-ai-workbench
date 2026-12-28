<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import type { Decision } from '../facts/review'
import { fields, positions, targets, type Line, type ShopRead, type State } from './content'

const props = defineProps<{
  decision: Decision, busy: boolean, load: (mapping?: string) => Promise<ShopRead<State>>,
}>()
const supported = computed(() => Object.hasOwn(targets, props.decision.mapping) && props.decision.purposes.includes('CONTENT'))
const impact = { BLOCK: '明确受影响', REVIEW: '需核实', PASS: '仍符合' }

// A corrected sentence can lose its earlier reference. Match both snapshots, but use today's check for impact.
function trace(state: State, decision: Decision) {
  const references = (line?: Line) => line?.refs.some(r =>
    r.mapping === decision.mapping && r.decisionId === decision.id)
  const draft = !state.draft ? [] : positions.flatMap(field => {
    const saved = references(state.savedReport?.lines.find(l => l.field === field))
    const current = state.report?.lines.find(l => l.field === field)
    const now = references(current)
    if (!saved && !now) return []
    const when = saved && now ? '保存时与当前' : saved ? '保存时' : '当前'
    return [{ field, when, status: current?.status }]
  })
  const files = state.deliveries.flatMap(file =>
    file.report.lines.filter(references).map(({ field }) => ({
      id: file.id, name: file.name, version: file.draftVersion, field, blocked: file.affectedFields.includes(field),
    })))
  return {
    version: state.draftVersion, hasDraft: !!state.draft, hasFiles: !!state.deliveries.length, draft, files,
    incomplete: !!state.draft && (!state.savedReport || !state.report),
  }
}

const result = shallowRef<ReturnType<typeof trace>>()
const pending = ref(false)
const failed = ref(false)
let turn = 0
watch([() => props.decision, () => props.decision.id, () => props.decision.mapping, supported], () => {
  turn++
  pending.value = false
  failed.value = false
  result.value = undefined
})

async function read() {
  if (props.busy || pending.value || !supported.value) return
  const request = ++turn
  const { mapping } = props.decision
  result.value = undefined
  pending.value = true
  failed.value = false
  try {
    const state = await props.load(mapping)
    if (request !== turn) return
    if (state?.mapping === mapping && state.listings.some(l => l.mapping === mapping)) {
      result.value = trace(state, props.decision)
    } else failed.value = true
  } catch {
    if (request === turn) failed.value = true
  } finally {
    if (request === turn) pending.value = false
  }
}
</script>

<template>
  <template v-if="supported">
    <div class="inline">
      <button type="button" :disabled="busy || pending" @click="read">查看文案引用</button>
      <span role="status">
        <template v-if="pending">正在核对引用…</template>
        <template v-else-if="failed">读取失败，请刷新并核对店铺权限。</template>
        <template v-else-if="result">{{ decision.mapping }} · 已核对当前保存稿与交付记录</template>
      </span>
    </div>
    <template v-if="result">
      <p v-if="!result.hasDraft">暂无保存稿。</p>
      <p v-else-if="result.incomplete" class="caution">稿件校验记录不全，部分引用未覆盖。</p>
      <p v-else-if="!result.draft.length">当前保存稿 v{{ result.version }} 未引用此决定。</p>
      <p v-for="line in result.draft" :key="line.field" :class="line.status === 'PASS' ? 'grant' : 'caution'">
        当前保存稿 v{{ result.version }} · {{ fields[line.field] }} · {{ line.when }}引用 ·
        {{ line.status ? impact[line.status] : '当前校验未覆盖' }}
      </p>
      <p v-for="file in result.files" :key="file.id + file.field" :class="{ caution: file.blocked }">
        已交付 · {{ file.name }} · 稿件 v{{ file.version }} · {{ fields[file.field] }} ·
        {{ file.blocked ? '明确受影响' : '该位置未阻断' }}
      </p>
      <p v-if="!result.hasFiles">暂无交付文件。</p>
      <p v-else-if="!result.files.length">已交付文件中未找到此决定的引用。</p>
      <p>未覆盖候选、其他未交付的历史稿和外部页面。</p>
    </template>
  </template>
</template>
