<script setup lang="ts">
import { computed } from 'vue'
import { checks, fields, sameSource, type Line, type State } from './content'

const props = defineProps<{ state: State, dirty: boolean }>()
const comparisons = computed(() => {
  const prior = props.state.savedReport
  return props.state.report?.lines.map(line => {
    const before = prior?.lines.find(saved => saved.field === line.field)
    const changed = !!before && (before.refs.length !== line.refs.length ||
      before.refs.some((ref, i) => !sameSource(ref, line.refs[i])))
    return { line, before, changed }
  }) ?? []
})
const affected = computed(() => comparisons.value.some(({ before, line, changed }) =>
  changed || (before && before.status !== line.status)))
function impact(status: Line['status'], before: Line['status']) {
  if (status === 'BLOCK') return before === 'BLOCK' ? '仍需修改' : '依据变化，需修改'
  return status === 'REVIEW' ? '请重新复核' : '原句保留'
}
</script>

<template>
  <section class="assessment">
    <div class="group">
      <h2>逐句校验 <span v-if="state.draft">· v{{ state.draftVersion }}</span></h2>
      <span v-if="state.report?.blocked" class="pill blocked">阻断交付</span>
      <span v-else-if="state.confirmed" class="pill">已确认</span>
      <span v-else-if="state.report && !state.requiresReview" class="pill">校验通过</span>
      <span v-else-if="state.report" class="pill pending">待复核</span>
    </div>
    <p v-if="dirty" class="caution">本地修改尚未校验。下列结果只对应已保存版本。</p>
    <p v-if="!state.report" class="muted">保存后将逐句核对商品款式、颜色、厚度和安装条件。</p>
    <template v-else>
      <p v-if="affected" class="caution">保存后的依据或校验结果有变化，原稿已保留。请核对下列位置。</p>
      <div v-for="{ line, before, changed } in comparisons" :key="line.field" class="assessment-line"
           :data-field="line.field" :data-status="line.status">
        <div class="group">
          <strong>{{ fields[line.field] }}</strong>
          <span class="pill" :class="{ blocked: line.status === 'BLOCK', pending: line.status === 'REVIEW' }">{{ checks[line.status] }}</span>
          <span v-if="affected && before" class="muted">{{ impact(line.status, before.status) }}</span>
        </div>
        <p v-if="state.draft?.[line.field]" class="quote">{{ state.draft[line.field] }}</p>
        <p class="muted">{{ line.reason }}</p>
        <template v-if="changed && before">
          <details v-for="ref in before.refs" :key="ref.decisionId + ref.lot">
            <summary>保存时 · {{ ref.mapping }} · {{ ref.lot }} · {{ ref.value }} {{ ref.unit }}</summary>
            <p>来源 v{{ ref.sourceVersion }} · 依据修订 {{ ref.evidenceRevision }}</p>
            <p>决定编号 {{ ref.decisionId }}</p>
            <p>原行编号 {{ ref.rowId }}</p>
          </details>
          <p v-if="!line.refs.length" class="muted">当前无可用依据。</p>
        </template>
        <details v-for="ref in line.refs" :key="ref.decisionId + ref.lot">
          <summary>现行 · {{ ref.mapping }} · {{ ref.lot }} · {{ ref.value }} {{ ref.unit }}</summary>
          <p>来源 v{{ ref.sourceVersion }} · 依据修订 {{ ref.evidenceRevision }}</p>
          <p>决定编号 {{ ref.decisionId }}</p>
          <p>原行编号 {{ ref.rowId }}</p>
        </details>
      </div>
      <p class="muted">校验规则 · {{ state.report.ruleVersion }}</p>
    </template>
    <slot />
  </section>
</template>
