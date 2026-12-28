<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { attributes } from './imports'
import { activeDecisions, period, purposes, time, uses, type Lookup, type Purpose, type Result, type Scope } from './review'
import DecisionRecord from './DecisionRecord.vue'
import OffsetInput from './OffsetInput.vue'

const props = defineProps<Scope & { lookup: (input: Lookup) => Promise<Result | undefined> }>()
const selection = defineModel<Lookup['use']>('use', { required: true })
const proofId = defineModel<string>('proofId', { required: true })
const historical = props.listing.market === 'HISTORY'
const purpose = ref<Purpose>(historical ? 'INTERNAL' : 'ANSWER')
const use = historical ? ref<Lookup['use']>('HISTORY') : selection
const attribute = ref(props.listing.variant === '盒装' ? 'quantity' : 'thickness')
const at = ref(use.value === 'OWNED' ? '' : '2026-12-20T09:05:30+08:00')
const proofs = computed(() => props.state.proofs.filter(p => p.mapping === props.state.mapping))
const results = shallowRef<Result[]>([])
watch(use, () => {
  proofId.value = ''
  if (use.value === 'OWNED' && purpose.value === 'CONTENT') purpose.value = 'ANSWER'
})
watch(() => props.state, () => { results.value = [] })

function otherLots(result: Result) {
  if (result.use !== 'CURRENT') return []
  const instant = Date.parse(result.at)
  return activeDecisions(props.state).filter(d => !result.lots.includes(d.lot) && d.attribute === result.attribute &&
    d.grants.some(g => g.purpose === result.purpose && Date.parse(g.from) <= instant &&
      (!g.until || Date.parse(g.until) > instant)))
}

async function search() {
  if (!at.value || props.busy) return
  const result = await props.lookup({
    mapping: props.state.mapping, attribute: attribute.value, purpose: purpose.value, at: at.value, use: use.value,
    proofId: use.value === 'OWNED' ? proofId.value || null : null,
  })
  if (result && result.mapping === props.state.mapping) results.value = [result, ...results.value.slice(0, 1)]
}
</script>

<template>
  <form @submit.prevent="search">
    <h2>依据试查</h2>
    <fieldset :disabled="busy">
      <label>查询情形
        <select v-model="use" aria-label="查询情形" :disabled="historical">
          <option v-for="(name, code) in uses" v-show="historical === (code === 'HISTORY')" :key="code" :value="code">{{ name }}</option>
        </select>
      </label>
      <template v-if="use === 'OWNED'">
        <label>实物证明
          <select v-model="proofId" aria-label="实物证明">
            <option value="">暂无证明</option>
            <option v-for="proof in proofs" :key="proof.id" :value="proof.id">{{ proof.label }}</option>
          </select>
        </label>
        <p>没有实证时须补充证明，不能从订单日期推断批次。</p>
      </template>
      <div class="pair">
        <label>查询属性
          <select v-model="attribute" aria-label="查询属性">
            <option v-for="[code, name] in attributes" :key="code" :value="code">{{ name }}</option>
          </select>
        </label>
        <label>查询用途
          <select v-model="purpose" aria-label="查询用途" :disabled="historical">
            <option v-for="(name, code) in purposes" :key="code" :value="code" :disabled="use === 'OWNED' && code === 'CONTENT'">{{ name }}</option>
          </select>
        </label>
      </div>
      <OffsetInput v-model="at" label="查询时间" />
      <div class="inline">
        <span>换批样例</span>
        <button v-for="point in ['09:05:30', '09:06:00']" :key="point" type="button"
                @click="at = '2026-12-20T' + point + '+08:00'">{{ point }}</button>
      </div>
      <button class="primary" :disabled="!at || busy">查询依据</button>
    </fieldset>
  </form>
  <section aria-live="polite">
    <h2>查询结果</h2>
    <p v-if="!results.length">请选择时刻和用途后查询。这里仅核对已批依据，未向顾客发送任何内容。</p>
    <div v-for="(result, i) in results" :key="i" :class="i ? 'lookup-previous' : 'lookup-result'">
      <h3>{{ i ? '上一次查询' : '最近一次查询' }} · {{ time(result.at) }}</h3>
      <p>{{ result.mapping }} · {{ uses[result.use] }} · {{ attributes.get(result.attribute) }} · {{ purposes[result.purpose] }}</p>
      <p v-if="result.proofId">{{ proofs.find(p => p.id === result.proofId)?.label }}</p>
      <p v-if="result.window">供货版本 {{ result.supplyVersion }} · {{ period(result.window) }}</p>
      <p v-if="result.pending" class="caution">待核 · {{ result.pending }}</p>
      <p v-if="result.lots.length > 1" class="caution">可能混发，请逐批核对，不能作统一承诺。</p>
      <p v-if="result.lots.length">适用批次 · {{ result.lots.join('、') || '历史款' }}</p>
      <p v-for="d in otherLots(result)" :key="d.id" class="caution">
        {{ d.lot }} 已批准，此时未列入已知供货范围。
      </p>
      <DecisionRecord v-for="d in result.decisions" :key="d.id" :item="d" :state="state" />
    </div>
  </section>
</template>
