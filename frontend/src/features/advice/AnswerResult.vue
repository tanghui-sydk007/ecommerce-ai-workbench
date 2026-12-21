<script setup lang="ts">
import { computed } from 'vue'
import { attributes, levels } from '../facts/imports'
import { period, purposes, time, uses } from '../facts/review'
import { conclusions, type Question, type Result } from './advice'
import ReplyText from './ReplyText.vue'

const props = defineProps<{ result: Result, locale: Question['locale'], reviewUrl: string, proofLabel?: string }>()
const basis = computed(() => props.result.basis)
const reply = computed(() => basis.value.purpose === 'ANSWER' && basis.value.use !== 'HISTORY' ? props.result.reply : null)
const historyUrl = computed(() => props.reviewUrl + '&mapping=' + encodeURIComponent(basis.value.mapping) + '&history=1')
</script>

<template>
  <div class="answer-result">
    <section v-if="reply" class="answer-public" aria-label="公开预览">
      <h2>公开预览 · {{ conclusions[reply.conclusion] }}</h2>
      <ReplyText :reply="reply" :locale="locale" />
    </section>
    <section class="answer-basis" aria-label="内部依据">
      <h2>内部依据</h2>
      <template v-if="result.internalReply">
        <h3>仅供内部核对 · {{ conclusions[result.internalReply.conclusion] }}</h3>
        <ReplyText :reply="result.internalReply" :locale="locale" />
      </template>
      <p>{{ basis.mapping }} · {{ uses[basis.use] }} · {{ purposes[basis.purpose] }} · {{ time(basis.at) }}</p>
      <p v-if="proofLabel">{{ proofLabel }}</p>
      <p v-if="basis.window">供货记录 {{ basis.window.version }} · {{ period(basis.window) }}</p>
      <p v-if="basis.pending" class="attention">{{ basis.pending }}</p>
      <p v-if="basis.lots.length > 1" class="attention">可能混发 · {{ basis.lots.join('、') }}</p>
      <p v-for="batch in result.batches" :key="batch.lot">{{ batch.lot || '历史款' }} · {{ conclusions[batch.conclusion] }}</p>
      <div v-for="d in basis.decisions" :key="d.id" class="entry">
        <strong>{{ d.lot || '历史款' }} · {{ attributes.get(d.attribute) }} · {{ levels.get(d.level) }} · {{ d.value }} {{ d.unit }}</strong>
        <p>{{ d.part === 'MAX' ? '仅核上限，端点未批' : '整项' }} · 决定 {{ d.version }} · 来源 v{{ d.sourceVersion }} · 依据修订 {{ d.evidenceRevision }}</p>
        <details>
          <summary>查看审定记录</summary>
          <p>{{ d.reason }}</p>
          <p>适用时段 · {{ period(d) }}</p>
          <p>原始行 · {{ d.rowId }}</p>
          <p>决定编号 · {{ d.id }}</p>
        </details>
      </div>
      <p>规则版本 · {{ result.ruleVersion }}</p>
      <p><a :href="historyUrl">回看原文与历史</a> · {{ basis.mapping }} 变更记录</p>
    </section>
  </div>
</template>
