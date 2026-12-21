<script setup lang="ts">
import { actions, author, period, purposes, time, type Decision, type ReviewState } from './review'
import { attributes, levels } from './imports'
import RowSource from './RowSource.vue'

defineProps<{ state: ReviewState, item: Decision }>()
</script>

<template>
  <div class="entry">
    <strong>{{ item.lot || '历史款' }} · {{ attributes.get(item.attribute) || item.attribute }}
      <template v-if="item.value"> · {{ item.value }} {{ item.unit }}</template>
    </strong>
    <p>{{ actions[item.action] }} · {{ levels.get(item.level) || item.level }} ·
      {{ item.part === 'MAX' ? '仅核上限，端点未批' : '整项' }} · {{ item.purposes.map(p => purposes[p]).join('、') }}</p>
    <p>{{ period(item) }}</p>
    <p>决定 {{ item.version }} · {{ author(state, item.actorId) }} · {{ time(item.at) }}</p>
    <p v-if="item.authorityId" class="grant">{{ item.selfReview ? '授权自审' : '沿用可信上游' }}</p>
    <p>{{ item.reason }}</p>
    <p v-if="item.predecessorId">关联决定 {{ state.reviews.decisions.find(d => d.id === item.predecessorId)?.version || '不可见' }}</p>
    <p v-for="(grant, i) in item.grants" :key="i" class="grant">{{ purposes[grant.purpose] }} · {{ period(grant) }}</p>
    <p v-if="item.grants && !item.grants.length">没有可用授权</p>
    <details>
      <summary>查看原文 · 来源 v{{ item.sourceVersion }} · 依据修订 {{ item.evidenceRevision }}</summary>
      <RowSource :state="state" :id="item.rowId" />
    </details>
    <slot />
  </div>
</template>
