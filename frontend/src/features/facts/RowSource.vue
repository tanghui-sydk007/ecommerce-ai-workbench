<script setup lang="ts">
import { computed } from 'vue'
import { author, type ReviewState } from './review'

const props = defineProps<{ state: ReviewState, id: string }>()
const file = computed(() => props.state.imports.batches.find(b => b.rows.some(r => r.id === props.id)))
const row = computed(() => file.value?.rows.find(r => r.id === props.id))
</script>

<template>
  <div v-if="file && row" class="source">
    <p>{{ file.fileName }} · 第 {{ row.line }} 行 · 来源 v{{ row.sourceVersion }} · 依据修订 {{ row.evidenceRevision }}
      <span v-if="row.actorId"> · {{ author(state, row.actorId) }}</span></p>
    <pre>{{ row.raw }}</pre>
  </div>
  <p v-else>该来源已不可见，请核对授权和修订。</p>
</template>
