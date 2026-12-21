<script setup lang="ts">
import { computed } from 'vue'
import { attributes } from './imports'
import { activeDecisions, type Interval, type ReviewState } from './review'

const props = defineProps<{ state: ReviewState, from: string, until: string, attribute?: string | null }>()
function overlaps(range: Interval) {
  return (!props.until || Date.parse(range.from) < Date.parse(props.until)) &&
    (!range.until || Date.parse(props.from) < Date.parse(range.until))
}
const lots = computed(() => new Set(props.state.supply.windows.filter(w => w.active && overlaps(w)).flatMap(w => w.lots)))
const approved = computed(() => activeDecisions(props.state).filter(d =>
  (!props.attribute || d.attribute === props.attribute) && d.grants.some(overlaps)))
</script>

<template>
  <p>时段内已知供货 · {{ [...lots].join('、') || '暂无' }}</p>
  <p v-if="!approved.length">时段内暂无对应批准值。</p>
  <p v-for="d in approved" :key="d.id">已批 · {{ d.lot || '历史款' }} · {{ attributes.get(d.attribute) }}
    {{ d.value }} {{ d.unit }}{{ d.part === 'MAX' ? '（仅上限）' : '' }}</p>
</template>
