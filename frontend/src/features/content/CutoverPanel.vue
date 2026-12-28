<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { fields, targets, when, type Checklist, type Reference } from './content'

const props = defineProps<{
  busy: boolean, reviewUrl: string, imageUrl?: string, load: () => Promise<Checklist | undefined>,
}>()
const emit = defineEmits<{ open: [mapping: string], visible: [mappings: string[]] }>()
const snapshot = shallowRef<Checklist>()
const pending = ref(false)
const labels = { CHANGE: '要改', KEEP: '保留', NEEDS_EVIDENCE: '缺证' }
const counts = computed(() => {
  const totals = { CHANGE: 0, KEEP: 0, NEEDS_EVIDENCE: 0 }
  for (const shop of snapshot.value?.shops ?? []) for (const row of shop.rows) totals[row.action]++
  return totals
})

function describe(refs: Reference[]) {
  return refs.map(r => r.lot + ' · ' + r.value.replace(/^\[(\d+),(\d+)\]$/, '$1–$2') +
    ' ' + r.unit + '（原文 v' + r.sourceVersion + '，依据 r' + r.evidenceRevision + '）').join(' / ')
}

let active = true
async function refresh() {
  if (pending.value) return
  pending.value = true
  snapshot.value = undefined
  try {
    const next = await props.load()
    // A superseded read has no directory. Only a returned snapshot can narrow the session.
    if (!active || !next) return
    if (next.shops.length) snapshot.value = next
    emit('visible', next.shops.map(s => s.listing.mapping))
  } finally {
    pending.value = false
  }
}
onMounted(refresh)
onUnmounted(() => { active = false })
</script>

<template>
  <div class="cutover">
    <div class="group heading">
      <h1>换批清单</h1>
      <button class="outline" :disabled="busy || pending" @click="refresh">重新核对</button>
    </div>
    <p v-if="pending" role="status">正在核对授权店铺的供货与已保存稿…</p>
    <p v-else-if="!snapshot" role="alert" class="caution">未读到清单，请核对商品资料权限后重试。</p>
    <template v-else>
      <div class="group">
        <strong class="pill blocked">要改 {{ counts.CHANGE }}</strong>
        <strong class="pill">保留 {{ counts.KEEP }}</strong>
        <strong class="pill pending">缺证 {{ counts.NEEDS_EVIDENCE }}</strong>
        <span class="muted">核对时间 {{ when(snapshot.checkedAt) }}（本地）· 只查获权店铺的已保存稿，不含未保存编辑或页面实见。</span>
      </div>
      <aside class="caution">旧单单独查证。选「查旧单」核对订单行或实物标签，缺少批次证明先追问。不要套用现售范围。</aside>
      <div class="shops">
        <section v-for="shop in snapshot.shops" :key="shop.listing.mapping" :data-shop="shop.listing.mapping">
          <div class="group">
            <h2>{{ targets[shop.listing.mapping] }}</h2>
            <button class="outline" :disabled="busy" @click="emit('open', shop.listing.mapping)">核对本站稿</button>
          </div>
          <p class="muted">{{ shop.listing.mapping }} · {{ shop.listing.sku }} {{ shop.listing.variant }} ·
            {{ shop.draftVersion ? '已保存 v' + shop.draftVersion : '未保存稿件' }}</p>
          <div class="proposal">
            <div class="group heading">
              <strong>{{ shop.supply?.active && shop.supply.lots.length ? '现售 ' + shop.supply.lots.join(' / ') : '待核供货' }}</strong>
              <div class="group">
                <a :href="reviewUrl + '&mapping=' + encodeURIComponent(shop.listing.mapping) + '&history=1'">审定与供货</a>
                <a :href="reviewUrl + '&mapping=' + encodeURIComponent(shop.listing.mapping) + '&use=OWNED'">查旧单</a>
                <a v-if="imageUrl && shop.listing.mapping === 'L-US'" :href="imageUrl">核对图二</a>
              </div>
            </div>
            <details v-if="shop.supply">
              <summary>供货 v{{ shop.supply.version }} · {{ shop.supply.from.replace('T', ' ') }} 起</summary>
              <p v-if="shop.supply.until">至 {{ shop.supply.until.replace('T', ' ') }}（不含）</p>
              <p>{{ shop.supply.reason }}</p>
              <p>凭据 {{ shop.supply.evidenceId }}</p>
            </details>
          </div>
          <div v-for="row in shop.rows" :key="row.field" class="assessment-line"
               :data-field="row.field" :data-action="row.action">
            <div class="group">
              <strong>{{ fields[row.field] }}</strong>
              <span class="pill" :class="{ blocked: row.action === 'CHANGE', pending: row.action === 'NEEDS_EVIDENCE' }">
                {{ labels[row.action] }}
              </span>
            </div>
            <p class="quote">{{ row.text || '未填写' }}</p>
            <p v-if="row.saved.length" class="muted">保存时　{{ describe(row.saved) }}</p>
            <p v-if="row.current.length" class="basis">现售依据　{{ describe(row.current) }}</p>
            <p class="muted">{{ row.reason }}</p>
          </div>
        </section>
      </div>
    </template>
  </div>
</template>

<style scoped>
.cutover, .shops { display: grid; gap: 16px; min-width: 0; }
.shops { grid-template-columns: repeat(auto-fit, minmax(min(100%, 365px), 1fr)); align-items: start; }
.cutover section { gap: 12px; }
.proposal details { margin-top: 8px; }
.basis, .cutover a { font-size: 13px; color: var(--brand); font-weight: 600; }
[data-action="CHANGE"] .quote { color: #942c13; }
</style>
