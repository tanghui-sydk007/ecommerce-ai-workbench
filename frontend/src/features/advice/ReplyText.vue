<script setup lang="ts">
import type { Question, Reply } from './advice'

defineProps<{ reply: Reply, locale: Question['locale'] }>()
</script>

<template>
  <p class="answer-text" :lang="locale">{{ reply.text }}</p>
  <template v-if="reply.conditions.length">
    <h3>适用条件</h3>
    <p v-for="line in reply.conditions" :key="line" :lang="locale">{{ line }}</p>
  </template>
  <template v-if="reply.followUp">
    <h3>需要追问</h3>
    <p :lang="locale">{{ reply.followUp }}</p>
  </template>
  <template v-if="reply.excerpts.length">
    <h3>依据摘录</h3>
    <p v-for="excerpt in reply.excerpts" :key="excerpt" :lang="locale">{{ excerpt }}</p>
  </template>
</template>
