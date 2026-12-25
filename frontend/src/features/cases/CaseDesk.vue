<script setup lang="ts">
import { ref, shallowRef, watch } from 'vue'
import { ArrowLeft, ArrowRight, ChatDotRound, Refresh } from '@element-plus/icons-vue'
import CaseDetail from './CaseDetail.vue'
import CorrectionPanel from './CorrectionPanel.vue'
import { when, type Assignment, type Detail, type Inbox, type Kind } from './cases'
import './cases.css'

const props = defineProps<{
  session: object
  target: string
  busy: boolean
  origin: string
  load: <T>(parts: string[], body?: object, query?: Record<string, string>) => Promise<T | undefined>
  download: (id: string, type: 'attachment' | 'export', name: string) => Promise<boolean>
}>()

const inbox = shallowRef<Inbox>()
const detail = shallowRef<Detail>()
const message = ref('')
let epoch = 0

function link(id: string) {
  return '#/cases/' + id + '?panel=contacts&from=' + props.origin
}

async function read(sync = false) {
  const run = ++epoch
  message.value = ''
  detail.value = undefined
  inbox.value = undefined
  const data = sync ? await props.load<Inbox>(['sync'], {}) : await props.load<Inbox>([])
  if (!data || run !== epoch) return
  inbox.value = data
  if (sync) message.value = '已核对获准来源，重复来信只计一次。'
  if (props.target === 'japan') return
  if (!data.queue.items.some(t => t.id === props.target)) {
    message.value = '该事项当前不可用，请核对授权。'
    return
  }
  const item = await props.load<Detail>([props.target])
  if (run === epoch) detail.value = item
}

async function write(kind: Kind, draft?: string) {
  const d = detail.value
  if (!d || props.busy) return
  const change = { requestId: crypto.randomUUID(), version: d.version, assignment: d.assignment, kind,
    ...(draft !== undefined && { draft, basis: d.advice.basis }) }
  const saved = await props.load<Detail>([d.item.id], change)
  if (saved) await read()
}

async function assign(operation: Assignment, reason: string) {
  const d = detail.value
  if (!d || props.busy) return
  const saved = await props.load<Inbox>([d.item.id, 'assign', operation], {
    requestKey: crypto.randomUUID(), expectedRevision: d.assignment, reason,
  })
  if (saved) await read()
}

async function readFile(type: 'attachment' | 'export') {
  const d = detail.value
  if (!d || props.busy) return
  const ok = await props.download(d.item.id, type, type === 'attachment' ? d.attachment! : 'contact.txt')
  await read()
  if (!ok) message.value = '文件不可用，已重新核对权限。'
}

// The shell refreshes the authenticated desk on navigation, focus and explicit refresh.
watch(() => props.session, () => void read(), { immediate: true })
watch(() => props.target, () => {
  epoch++
  detail.value = undefined
  inbox.value = undefined
  if (!props.busy) void read()
})
</script>

<template>
  <main class="case-desk">
    <header>
      <a :href="'#/' + origin"><ArrowLeft />返回{{ origin === 'inbox' ? '待办' : '问题处理' }}</a>
      <span>本机合成回放 · 不连接渠道</span>
    </header>
    <div class="case-heading">
      <h1>日店客服待办</h1>
      <button v-if="inbox?.queue.canSync" :disabled="busy" @click="read(true)"><Refresh />同步获准来信</button>
    </div>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="!inbox">正在核对权限与记录…</p>
    <p v-else-if="!inbox.queue.counts" class="case-muted">
      {{ inbox.needsStaff ? '请补充客服岗位配置。' : '请联系管理员核对岗位授权。' }}
    </p>
    <template v-else>
      <p v-if="inbox.needsStaff">请补充客服岗位配置。</p>
      <section class="case-counts" aria-label="获准范围统计">
        <span>来信 <b>{{ inbox.queue.counts.messages }}</b></span>
        <span>订单 <b>{{ inbox.queue.counts.orders }}</b></span>
        <span>已核 B <b>{{ inbox.queue.counts.verifiedB }}</b></span>
        <span>款式待核 <b>{{ inbox.queue.counts.pending }}</b></span>
        <span>未关联 <b>{{ inbox.queue.counts.unlinked }}</b></span>
        <span>已核客户 <b>{{ inbox.queue.counts.buyers }}</b></span>
        <span>身份待核 <b>{{ inbox.queue.counts.unknownBuyer }}</b></span>
      </section>
      <div class="case-layout" :class="{ selected: detail }">
        <aside aria-label="可办理工单">
          <h2>获准工单</h2>
          <p v-if="!inbox.queue.items.length">从日店客服台同步来信后查看。</p>
          <a v-for="t in inbox.queue.items" :key="t.id" :href="link(t.id)" :aria-current="target === t.id">
            <strong><ChatDotRound />{{ t.ticket }}<ArrowRight /></strong>
            <span>{{ t.messages }} 条来信 · {{ t.edition ? t.edition + ' 款' : '款式待核' }}</span>
            <span>{{ t.canClaim ? '待认领' : t.owner ? inbox.staff[t.owner] : '待分派' }} · {{ t.ended ? '沟通已结束' : when(t.due) + ' 截止' }}</span>
          </a>
          <small>统计按获准汇总范围计算。原文与附件逐单授权，截止按日本时间显示。</small>
        </aside>
        <CaseDetail v-if="detail" :key="detail.item.id" :data="detail" :staff="inbox.staff" :busy="busy"
                    :back="link('japan')" @write="write" @assign="assign" @download="readFile" />
        <div v-else-if="target === 'japan'" class="case-intro">
          <h2>核对来信与处理进度</h2>
          <p>选择工单，先看订单行和实物依据，再拟写日文答复。已保存的处理记录会随原工单交接。</p>
          <p>发送与沟通结果以原客服台凭据为准。这里仅回读合成记录。</p>
        </div>
      </div>
      <CorrectionPanel :session="session" :staff="inbox.staff" :busy="busy" :load="load" />
    </template>
  </main>
</template>
