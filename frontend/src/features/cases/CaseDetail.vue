<script setup lang="ts">
import { computed, ref } from 'vue'
import { ArrowLeft, Paperclip } from '@element-plus/icons-vue'
import { communication, labels, reasons, when, type Detail, type Kind, type Assignment } from './cases'

const props = defineProps<{ data: Detail, staff: Record<string, string>, busy: boolean, back: string }>()
const emit = defineEmits<{
  write: [kind: Kind, draft?: string]
  assign: [operation: Assignment, reason: string]
  download: [type: 'attachment' | 'export']
}>()
const state = computed(() => communication(props.data.history, props.data.item.ended, props.data.mail))
const paused = computed(() => props.data.intake?.needsReview && props.data.intake.intent === '意图待核')
const reply = ref(state.value.draft || props.data.advice.publicText || '')
const reason = ref('HANDOFF')
const canDraft = computed(() => props.data.item.mine && !props.data.item.ended && props.data.advice.publicText)
const greeting = 'ご連絡ありがとうございます。'
const closing = 'よろしくお願いいたします。'
const variant = computed(() => {
  const core = props.data.advice.publicText
  if (!core) return null
  for (const start of ['', greeting, 'お問い合わせありがとうございます。']) {
    for (const end of ['', closing, 'ご確認をお願いいたします。']) {
      if (reply.value === start + core + end) return { start, core, end }
    }
  }
  return null
})
function decorate(part: 'start' | 'end') {
  if (!variant.value) return
  const { start, core, end } = variant.value
  reply.value = (part === 'start' && !start ? greeting : start) + core + (part === 'end' && !end ? closing : end)
}
const policyClock = { ORDER: '下单', APPLICATION: '申请', UNKNOWN: '事件待补' }

function policyMoment(policy: Detail['policies'][number]) {
  const event = policyClock[policy.event]
  if (policy.timeDisputed || policy.event === 'UNKNOWN') return event
  return policy.at ? `${event} ${when(policy.at)}` : `${event}时间待补`
}

function millimeters(text: string | null) {
  const match = /^(\d+(?:\.\d+)?)\s*(mm|cm)$/i.exec(text?.trim() ?? '')
  if (!match) return null
  const amount = Number(match[1]) * (match[2]?.toLowerCase() === 'cm' ? 10 : 1)
  return Number.isFinite(amount) ? amount : null
}
const different = computed(() => {
  const page = props.data.advice.page
  if (!page) return false
  const image = millimeters(page.image)
  const body = millimeters(page.body)
  return image !== null && body !== null && Math.abs(image - body) > 1e-9
})
const nextStep = computed(() => {
  const next = props.data.advice.next
  if (!props.data.item.ended || props.data.conflict || props.data.lineCount > 1) return next
  if (props.data.advice.resolved && props.data.advice.citations.length > 0
      && !props.data.intake?.needsReview && Boolean(props.data.intake?.measurement)) {
    return '原工单沟通已结束，页面问题仍需独立核实。'
  }
  return next ? `原工单沟通已结束，仍需核实：${next}；页面问题仍需独立核实。` : '原工单沟通已结束，页面问题仍需独立核实。'
})
</script>

<template>
  <div class="case-detail">
    <a class="case-back" :href="back"><ArrowLeft />工单列表</a>
    <div class="case-heading">
      <h2>{{ data.item.ticket }} · {{ data.intake?.intent ?? '待人工核对' }}</h2>
      <button v-if="data.item.canClaim" class="primary" :disabled="busy"
              @click="emit('assign', 'CLAIM', 'REASSIGNED')">认领原工单</button>
      <strong v-else>{{ data.item.owner ? staff[data.item.owner] : '待分派' }}</strong>
    </div>
    <p class="case-muted">{{ data.source }} · 订单 {{ data.item.order || '待关联' }}
      · {{ data.lineCount > 1 ? `涉及 ${data.lineCount} 个订单行` : `行 ${data.line || '待核'}` }}
      · {{ data.zone }} · {{ data.deadlineRef }}</p>
    <div class="case-status">
      <span>拟答 · {{ state.draftStatus }}</span>
      <span>本轮 · {{ state.receipt }}</span>
      <span>{{ state.result }}</span>
    </div>
    <section class="case-next">
      <h3>内部建议</h3>
      <p>{{ nextStep }}</p>
      <p>截止 {{ when(data.item.due) }} · {{ data.item.ended ? '提醒已停止' : '当前提醒' }}
        <template v-if="data.correctionReason"> · 原提醒 {{ when(data.originalDue) }} 已撤销，{{ data.correctionReason }}</template>
      </p>
      <button v-if="data.item.mine && data.correctionAvailable && !data.item.ended"
              :disabled="busy" @click="emit('write', 'DEADLINE')">同步原工单改期</button>
    </section>
    <section>
      <div class="case-heading">
        <h3>来信与证据</h3>
        <small v-if="data.intake">{{ data.intake.language }} · 本地固定响应 {{ data.intake.model }}</small>
      </div>
      <p v-for="m in data.mail" :key="m.message + '-' + m.revision" class="case-mail">
        <small>{{ m.message }} · v{{ m.revision }} · {{ when(m.received) }}
          <template v-if="data.lineCount > 1"><br>订单行 {{ m.line || '待核' }}</template>
        </small>
        <span lang="ja">{{ m.excerpt }}</span>
      </p>
      <div class="case-actions">
        <button v-if="data.canDownload" :disabled="busy" @click="emit('download','attachment')">
          <Paperclip />{{ data.attachment }}
        </button>
        <span v-else-if="data.attachment">{{ data.attachment }}</span>
        <button v-if="data.canExport" :disabled="busy" @click="emit('download','export')">导出本单来信</button>
      </div>
      <dl>
        <dt>买家陈述</dt>
        <dd v-if="paused">当前诉求待核，已暂停安装咨询</dd>
        <dd v-else>{{ data.intake?.product || '待人工核对' }} · 桌板 {{ data.intake?.measurement ?? '厚度待核' }}</dd>
        <dt>实物依据</dt>
        <dd v-if="data.label">{{ data.label.edition }} 款 · {{ data.label.lot }} · {{ data.label.proof.reference }}</dd>
        <dd v-else-if="paused">暂不索取安装资料</dd>
        <dd v-else-if="data.labelChanged">原标签依据已不匹配，款式和批次待复核</dd>
        <dd v-else>实物款式待核
          <button v-if="data.item.mine && data.line && !data.conflict && (!data.intake || data.intake.intent === '安装适配')"
                  :disabled="busy"
                  @click="emit('write','LABEL')">核对本单补充标签</button>
        </dd>
        <dt>已审事实</dt>
        <dd v-if="!data.advice.citations.length">暂无可引用的答复依据</dd>
        <dd v-for="fact in data.advice.citations" :key="fact.decision">
          {{ data.advice.maximumOnly ? '厚度上限' : '厚度' }} {{ fact.value }} {{ fact.unit }} · 对外答复 v{{ fact.version }} · 证据 #{{ fact.evidenceRevision }}
        </dd>
        <template v-if="data.advice.page">
          <dt>历史快照</dt><dd>{{ data.advice.page.mapping }} · {{ data.advice.page.position }}
            图片 {{ data.advice.page.image }}，正文 {{ data.advice.page.body }} · {{ when(data.advice.page.observed) }}</dd>
        </template>
        <template v-if="data.advice.page || data.advice.citations.length">
          <dt>页面待核</dt>
          <dd><template v-if="different">快照中正文与图片相矛盾，图片可能误导。</template>当前展示待核。缺购买时页面，无法确定买家当时所见。</dd>
        </template>
      </dl>
    </section>
    <section class="case-policy">
      <h3>政策依据 · 日本站</h3>
      <p v-for="policy in data.policies" :key="policy.name">
        <strong>{{ policy.name }}</strong> · {{ policyMoment(policy) }}
        <template v-if="policy.rule && policy.at">
          → {{ policy.rule.market }} {{ policy.rule.version }}
          <small>{{ policy.rule.basis }} · {{ when(policy.rule.from) }} 起
            {{ policy.rule.until ? '至 ' + when(policy.rule.until) + ' 前' : '，未设结束' }}</small>
        </template>
        <template v-else-if="policy.timeDisputed"> · 来源时间有变，核实前暂停引用政策</template>
        <template v-else-if="policy.at">
          · {{ policy.noCoverage ? '该时点无覆盖版本' : '版本或依据待核' }}，转人工查证
        </template>
        <template v-else> · 转人工查证</template>
      </p>
    </section>
    <section class="case-reply">
      <h3>对外拟答 · 日语</h3>
      <template v-if="canDraft">
        <label>改写问候与落款，保留已核正文
          <textarea v-model="reply" lang="ja" rows="3" maxlength="800" />
        </label>
        <div class="case-actions">
          <button :disabled="!variant" @click="decorate('start')">添加问候</button>
          <button :disabled="!variant" @click="decorate('end')">添加落款</button>
          <button @click="reply = data.advice.publicText || ''">恢复正文</button>
        </div>
        <p v-if="!variant" role="alert">请恢复已核正文并使用可选问候或落款，避免夹带内部意见和未经核准的承诺。</p>
        <div class="case-actions">
          <button class="primary" :disabled="busy || !variant" @click="emit('write','DRAFT',reply)">保存拟答</button>
          <button :disabled="busy || !variant" @click="emit('write','ADOPT',reply)">采纳拟答</button>
          <button v-if="state.draftStatus === '已保存'" :disabled="busy" @click="emit('write','DISCARD')">放弃拟答</button>
        </div>
      </template>
      <p v-else lang="ja">{{ state.draft || data.advice.publicText || '待核实后再拟答' }}</p>
      <p>采纳只保存稿件。原渠道的发送记录与处理结果分别核实，发送记录不证明原文一致。</p>
      <div v-if="data.item.mine && !data.conflict" class="case-actions">
        <button v-if="data.receiptAvailable" :disabled="busy" @click="emit('write','RECEIPT')">核对发送凭据</button>
        <span v-else-if="!state.verified">原工单暂缺本轮发送凭据，发送仍待核实。</span>
        <button v-if="!data.item.ended && data.outcomeAvailable" :disabled="busy" @click="emit('write','END')">核对沟通结束记录</button>
        <span v-else-if="!data.item.ended">原工单暂缺本轮结束凭据，沟通仍在进行。</span>
      </div>
    </section>
    <section>
      <h3>处理与交接记录</h3>
      <div v-if="data.item.mine" class="case-actions">
        <select v-model="reason" aria-label="交接原因">
          <option v-for="key in ['HANDOFF','ABSENCE','CORRECTION','MISSING_PROOF']" :key="key" :value="key">{{ reasons[key] }}</option>
        </select>
        <button v-if="data.canTransfer" :disabled="busy" @click="emit('assign','TRANSFER',reason)">转交获权同事</button>
        <button :disabled="busy" @click="emit('assign','RELEASE',reason)">退回待认领</button>
      </div>
      <p v-for="a in data.handoffs" :key="'a'+a.revision">
        <small>{{ when(a.at) }}</small> {{ staff[a.actorId] }} · {{ labels[a.operation] }} → {{ a.ownerId ? staff[a.ownerId] : '待认领' }} · {{ reasons[a.reason] }}
        <span v-if="data.missingAtHandoff[a.revision]"> · 当时进度 {{ data.missingAtHandoff[a.revision] }}</span>
      </p>
      <p v-for="e in data.history" :key="e.revision">
        <small>{{ when(e.at) }}</small> {{ staff[e.actor] }} · {{ labels[e.kind] }} {{ e.ref }}
        <span v-if="e.observed"> · 来源时间 {{ when(e.observed) }}</span>
        <span v-if="e.stale"> · 依据已变，旧稿暂停引用</span>
      </p>
    </section>
  </div>
</template>
