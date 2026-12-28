<script setup lang="ts">
import { computed, shallowRef, watch } from 'vue'
import { ArrowLeft, ArrowRight, Refresh } from '@element-plus/icons-vue'
import type { Item } from './cases'
import './cases.css'

const states = { UNVERIFIED: '待实见', MATCH: '实见相符', MISMATCH: '实见不符', CONFLICT: '记录冲突', UNCLEAR: '待复核' }
type Operation = 'CLAIM' | 'LINK' | 'REVIEW' | 'END' | 'SPLIT' | 'VERIFY' | 'CLOSE'
interface Supply {
  lot: string | null
  expected: string | null
  gap: string | null
  since: string | null
  version: number
}

interface Trace { by: string | null, at: string }
interface Row {
  claims: Trace[]
  verification: Trace | null
  item: Item
  line: string
  excerpt: string
  label: string | null
  result: string | null
  version: number
  assignment: number
  supply: Supply | null
  labelLot: string | null
  canLink: boolean
  supplyKey: string | null
  canReview: boolean
  reviews: string[]
  targetChanged: boolean
  picture: { basis: string | null, task: string | null, locationId: string | null, observationRef: string | null,
    id: string, slot: string, region: string, expected: string | null, state: keyof typeof states,
    value: string | null, asOf: string | null, version: number, reference: string | null, readable: boolean, linked: number, owner: string | null, due: string } | null
  supplement: string | null
  excluded: string | null
  shipping: boolean
  verified: boolean
  editable: boolean
  canVerify: boolean
  canEnd: boolean
  canClose: boolean
  history: { cycle: number, closedAt: string, reason: string, reopenReason: string | null, reopenedAt: string | null }[]
  closed: boolean
  reopened: number
}
interface Inbox { rows: Row[], canSync: boolean }

const props = defineProps<{
  session: { hasUsCases?: boolean }
  target: string
  origin: string
  busy: boolean
  load: <T>(parts: string[], body?: object) => Promise<T | undefined>
}>()

const inbox = shallowRef<Inbox>()
const row = computed(() => inbox.value?.rows.find(r => props.target === 'us/' + r.item.id))
const mine = computed(() => row.value?.editable && row.value.item.mine)
const canClaim = computed(() => row.value?.editable && row.value.item.canClaim)
const date = new Intl.DateTimeFormat('zh-CN', { timeZone: 'America/Los_Angeles', month: '2-digit',
  day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })

function at(value: string) {
  return date.format(new Date(value))
}

function link(id?: string) {
  return '#/cases/us' + (id ? '/' + id : '') + '?panel=contacts&from=' + props.origin
}

function productLink(r: Row, observation = false) {
  const p = r.picture
  if (!p?.readable || !p.task) return
  const params = new URLSearchParams({ from: props.origin, mapping: 'L-US', ticket: r.item.id })
  if (observation) {
    if (!p.observationRef) return
    params.set('panel', 'observation')
    params.set('observation', p.observationRef)
  } else {
    params.set('panel', 'display')
    if (p.locationId) params.set('place', p.locationId)
  }
  return '#/goods/' + encodeURIComponent(p.task) + '?' + params
}

function status(r: Row) {
  if (r.closed) return '已结案'
  if (r.canClose) return '待人工结案'
  if (r.reopened) return '已重开 · 待复核'
  if (r.shipping || r.excluded) return r.verified ? '已核错发' : '错发待核'
  if (!r.picture) return '待查原因'
  if (r.targetChanged && r.supply) return '供货已变 · 待复核'
  if (!r.label) return '待核实物'
  return r.picture.readable ? states[r.picture.state] : '实见不可见'
}

let epoch = 0
let pendingSwitch = false
async function read() {
  pendingSwitch = false
  const run = ++epoch
  inbox.value = undefined
  if (!props.session.hasUsCases) return
  const result = await props.load<Inbox>(['us'])
  if (run === epoch) inbox.value = result
}

async function write(action?: Operation) {
  if (props.busy) return
  const r = row.value
  if (action && !r) return
  const saved = action && r
    ? await props.load(['us', r.item.id], { requestId: crypto.randomUUID(), action, version: r.version,
      assignment: r.assignment, cycle: r.history.length, pageVersion: r.picture?.version ?? 0,
      ...(action === 'LINK' || action === 'REVIEW' ? { supplyKey: r.supplyKey } : {}) })
    : await props.load(['us', 'sync'], {})
  if (saved) await read()
}

// The parent refreshes the authorized desk on each hash change. Until it arrives, no
// row from the preceding inbox can stand in for a fresh read of the new target.
watch(() => props.target, () => {
  ++epoch
  inbox.value = undefined
  // Navigation can arrive while the desk refuses a second request during a write.
  pendingSwitch = props.busy
}, { flush: 'sync' })
watch(() => props.busy, busy => {
  if (!busy && pendingSwitch) void read()
})
watch(() => props.session, read, { immediate: true })
</script>

<template>
  <main class="case-desk us-cases">
    <header>
      <a :href="'#/' + origin"><ArrowLeft />返回{{ origin === 'inbox' ? '待办' : '问题处理' }}</a>
      <span>合成演示 · 美国太平洋时间 · 不发送消息</span>
    </header>
    <div class="case-heading">
      <h1>美店投诉工单</h1>
      <button v-if="inbox?.canSync" :disabled="busy" @click="write()"><Refresh />同步美店来信</button>
    </div>
    <p v-if="!session.hasUsCases">当前没有可查看的美店投诉。</p>
    <p v-else-if="!inbox">正在核对工单…</p>
    <div v-else-if="!inbox.rows.length" class="case-intro">
      <h2>从原工单开始</h2><p>同步获准来信，逐单核对实物与沟通结果。相似描述只能作为共因线索。</p>
    </div>
    <template v-else>
      <div class="case-counts">
        <span>获准工单 <b>{{ inbox.rows.length }}</b></span>
        <span>沟通结束 <b>{{ inbox.rows.filter(r => r.item.ended).length }}</b></span>
        <span>当前结案 <b>{{ inbox.rows.filter(r => r.closed).length }}</b></span>
        <span>累计重开 <b>{{ inbox.rows.reduce((n, r) => n + r.reopened, 0) }}</b></span>
      </div>
      <div class="case-layout" :class="{ selected: row }">
        <aside aria-label="美店工单">
          <h2>换批后投诉</h2>
          <a v-for="r in inbox.rows" :key="r.item.id" :href="link(r.item.id)" :aria-current="r === row">
            <strong>{{ r.item.ticket }}<ArrowRight /></strong>
            <span>订单行 {{ r.line }} · 订购 B 款</span>
            <span>{{ r.item.ended ? '沟通结束' : '沟通中' }} · {{ status(r) }}</span>
          </a>
        </aside>
        <div v-if="!row" class="case-intro">
          <h2>{{ target === 'us' ? '选择一笔工单核对' : '该工单当前不可用' }}</h2>
          <p>先查实物和订单行。错图可关联同一处商品核验，错发只在本单跟进。</p>
          <p>沟通结果和问题结案分别确认。商品页面回退时，只复查曾依赖该位置的结案。</p>
        </div>
        <div v-else :key="row.item.id" class="case-detail" aria-live="polite">
          <a class="case-back" :href="link()"><ArrowLeft />返回工单列表</a>
          <h2>{{ row.item.ticket }} · 订单 {{ row.item.order }} / {{ row.line }}</h2>
          <div class="case-status">
            <span>{{ mine ? '我负责' : canClaim ? '待认领' : '只读' }} · {{ at(row.item.due) }} 截止</span>
            <span>{{ row.item.ended ? '沟通已结束' : '沟通中' }}</span>
            <span>{{ status(row) }}</span>
            <button v-if="canClaim" class="primary" :disabled="busy" @click="write('CLAIM')">认领本单</button>
          </div>
          <p v-for="(claim, index) in row.claims" :key="index">
            接手记录 · {{ at(claim.at) }} · {{ claim.by || '经办同事' }}
          </p>
          <p lang="en-US" class="excerpt">{{ row.excerpt }}</p>
          <p>订购 B 款 · {{ row.label ? row.label + ' 已核 B / ' + row.labelLot : row.verified ? '已核实错发' : '收货实物须另核' }}</p>
          <small>买家陈述无法证明购买时页面。此处不认定责任或承诺补发。</small>

          <p v-for="(review, index) in row.reviews" :key="'review-' + index">本单复核记录 · {{ review }}</p>
          <section v-if="row.shipping || row.excluded">
            <h3>错发跟进<span v-if="row.excluded"> · 已解除本单的错图关联</span></h3>
            <p>{{ row.excluded || row.supplement }}</p>
            <p v-if="row.verified">已按本订单行核实错发。补发未承诺，商品改图进度不影响本单。</p>
            <button v-else-if="mine && row.canVerify" :disabled="busy" @click="write('VERIFY')">核实本单错发</button>
            <p v-else-if="mine">请先复核本单错发证明项及依据。</p>
            <small v-if="row.verification">错发核实人 {{ row.verification.by || '经办同事' }} · {{ at(row.verification.at) }}</small>
          </section>
          <section v-else>
            <h3>图二夹持上限 · {{ row.label ? '核对错图' : '疑似同因' }}</h3>
            <p v-if="!row.supply">当前无权查看商品供货。</p>
            <p v-else-if="row.supply.gap">{{ row.supply.gap }}</p>
            <p v-else>现售 {{ row.supply.lot }} · 已审上限 {{ row.supply.expected }} · 供货 v{{ row.supply.version }}
              <span v-if="row.supply.since"> · {{ row.supply.since }} 起</span>
              <strong v-if="row.labelLot && row.labelLot !== row.supply.lot">实物与现售不一致，请按实物另核。</strong>
            </p>
            <p v-if="row.targetChanged && row.supply && !row.closed" class="rollback">供货依据已变，须复核原关联，暂不能结案。</p>
            <template v-if="row.picture">
              <p>同一改图事项 · 关联 {{ row.picture.linked }} 单 · {{ at(row.picture.due) }} 截止</p>
              <dl>
                <dt>核验位置</dt><dd>L-US · B · en-US · {{ row.picture.slot }}（{{ row.picture.region }}）</dd>
                <dt>本单关联依据</dt><dd>{{ row.picture.basis || row.picture.expected || '当前不可见' }}</dd>
                <dt>商品实见</dt>
                <dd v-if="!row.picture.readable">当前无权查看</dd>
                <dd v-else>{{ states[row.picture.state] }}
                  <template v-if="row.picture.value"> · {{ row.picture.value }}</template>
                  <template v-if="row.picture.asOf"> · {{ at(row.picture.asOf) }}</template>
                  <template v-if="row.picture.owner"> · 实见登记人 {{ row.picture.owner }}</template>
                  <template v-if="row.picture.reference"> · {{ row.picture.reference }} · v{{ row.picture.version }}</template>
                </dd>
              </dl>
              <template v-if="mine && row.canReview">
                <p>核对上方现售时段和本单原依据后，可将本单转到现售时段。保留原记录，结案仍须核验本期实见。</p>
                <button :disabled="busy" @click="write('REVIEW')">复核并更新本单关联</button>
              </template>
              <p v-if="productLink(row)" class="proof-links">
                <a :href="productLink(row)">查看图二核验位置<ArrowRight /></a>
                <a v-if="productLink(row, true)" :href="productLink(row, true)">查看本次实见<ArrowRight /></a>
              </p>
              <small v-if="row.picture.readable">运营在商品的「页面与素材核验」登记实见后，刷新即可回读。受理回执不能证明页面已变更。</small>
            </template>
            <template v-else>
              <p v-if="row.canLink">已有相同供货依据和位置的改图事项时沿用原记录。</p>
              <button v-if="mine && row.canLink" :disabled="busy" @click="write('LINK')">关联图二核验</button>
            </template>
            <details v-if="row.supplement">
              <summary>查看本单发货补证</summary>
              <p>{{ row.supplement }}</p>
              <button v-if="mine" :disabled="busy" @click="write('SPLIT')">
                {{ row.picture ? '解除本单错图关联，转查错发' : '转查本单错发' }}
              </button>
            </details>
          </section>
          <section>
            <h3>原工单沟通</h3>
            <p v-if="row.item.ended">{{ row.result }} · 沟通结束，无发送记录</p>
            <button v-else-if="mine" :disabled="busy || !row.canEnd" @click="write('END')">核对本单沟通结束凭据</button>
          </section>
          <section v-if="!row.closed" class="case-next">
            <h3>{{ row.canClose ? '必需项已核实' : '结案前还需核对' }}</h3>
            <p v-if="!row.item.ended">核对本单沟通处理结果。</p>
            <p v-if="(row.shipping || row.excluded) && !row.verified">复核本单发货记录与订单行。</p>
            <p v-else-if="!row.shipping && !row.excluded && !row.label">核对本单实物和发货补证，暂不认定错图。</p>
            <p v-else-if="row.picture && !row.picture.readable">请由能查看商品实见的负责人复核。</p>
            <p v-else-if="row.targetChanged">请先核对供货时段、实物批次和图二关联。</p>
            <p v-else-if="!row.shipping && !row.excluded && row.picture?.state !== 'MATCH'">等待商品侧核实图二上限，当前不能结案。</p>
            <p v-else-if="canClaim">请认领本单后继续核对。</p>
            <p v-else-if="!mine">当前只读，由有权负责人核对。</p>
            <p v-else-if="!row.canClose">核对本单沟通结果与必需的结案依据。</p>
            <button v-if="mine && row.canClose" class="primary" :disabled="busy" @click="write('CLOSE')">确认本单已解决并结案</button>
          </section>
          <section v-for="h in row.history" :key="h.cycle">
            <h3>第 {{ h.cycle }} 次结案 · {{ at(h.closedAt) }}</h3>
            <p>{{ h.reason }}</p>
            <p v-if="h.reopenedAt" class="rollback">{{ at(h.reopenedAt) }} 重开 · {{ h.reopenReason }}</p>
          </section>
        </div>
      </div>
    </template>
  </main>
</template>

<style scoped>
.us-cases .excerpt { padding: 12px 16px; background: #f4f7fa; border-radius: 8px; color: #27445a; }
.us-cases details { margin-top: 14px; padding: 12px 16px; background: var(--wash); border-radius: 8px; }
.us-cases summary { cursor: pointer; font-weight: 600; color: var(--brand); }
.us-cases .rollback { color: #95440d; }
.us-cases h3 + button { margin-top: 10px; }
</style>
