<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Close, MagicStick, User } from '@element-plus/icons-vue'
import { people } from '../desk/model'
import type { Command, Desk, Ticket } from './useDesk'

const props = defineProps<{ ticket: Ticket, actor: Desk['actor'], busy: boolean }>()
const emit = defineEmits<{ submit: [command: Command] }>()
const owner = computed(() => props.ticket.owner === props.actor)
const history = computed(() => props.ticket.history.slice().reverse())
const generation = computed(() => props.ticket.generation)
const runs = computed(() => generation.value.runs)
const latest = computed(() => runs.value[0])
const pending = computed(() => runs.value.find(run => run.status === 'UNKNOWN'))
const ready = computed(() => runs.value.find(run => run.status === 'READY' &&
  run.draftVersion === generation.value.version && run.evidenceRevision === props.ticket.evidenceRevision && run.candidate))
const operations = { INITIALIZE: '创建待办', CLAIM: '认领', RELEASE: '退回', TRANSFER: '转交' }
const reasons = {
  SPEC_REVIEW: '核对规格差异', MISSING_PROOF: '补全批次证明', HANDOFF: '交接未完事项',
  CORRECTION: '需要更正', ABSENCE: '暂时缺席', REASSIGNED: '重新分配',
}
const states = {
  READY: '已生成候选', DISABLED: '模型已关闭，可手工处理', PAUSED: '调用暂停，可手工处理',
  NO_BUDGET: '模拟额度不足，可手工处理', UNKNOWN: '调用超时，待对账。请先手工处理，勿重复调用。',
  LATE: '迟到结果，仅供对比', STALE: '结果已过期',
}
const date = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'medium', hour12: false })
const mode = ref<'NORMAL' | 'DISABLED' | 'TIMEOUT'>('NORMAL')
const handoff = ref<HTMLDialogElement>()
const transfer = ref(false)
const reason = ref<'HANDOFF' | 'CORRECTION' | 'ABSENCE'>('HANDOFF')
const draft = ref(generation.value.draft)
const adoption = ref<string | null>(null)
const dirty = computed(() => adoption.value !== null || draft.value !== generation.value.draft)
const stale = ref(false)

function reset() {
  draft.value = generation.value.draft
  adoption.value = null
  stale.value = false
}

watch([() => props.ticket.revision, () => props.ticket.owner], () => {
  handoff.value?.close()
  reset()
})
watch(() => props.ticket.recipient, () => handoff.value?.close())
watch(generation, (next, previous) => {
  if (next.version === previous.version) return
  if (draft.value === next.draft || (!adoption.value && draft.value === previous.draft)) reset()
  else stale.value = true
})
watch(() => ready.value?.id, id => {
  if (adoption.value && adoption.value !== id) stale.value = true
})

function prepare(isTransfer: boolean) {
  transfer.value = isTransfer
  reason.value = isTransfer ? 'HANDOFF' : 'CORRECTION'
  handoff.value?.showModal()
}

function confirm() {
  if (!owner.value || props.busy || (transfer.value && !props.ticket.recipient)) return
  handoff.value?.close()
  emit('submit', { action: transfer.value ? 'transfer' : 'release', reason: reason.value })
}

function start(event: MouseEvent) {
  if (!props.busy && event.detail <= 1) emit('submit', { action: 'start', mode: mode.value })
}

function useCandidate() {
  if (!ready.value?.candidate || dirty.value) return
  draft.value = ready.value.candidate
  adoption.value = ready.value.id
}
</script>

<template>
  <div class="collaboration">
    <section>
      <div class="line">
        <h3><User />{{ history[0] ? reasons[history[0].reason] : '办理交接' }}</h3>
        <button v-if="ticket.canClaim" class="primary" :disabled="busy" @click="emit('submit', { action: 'claim', reason: 'REASSIGNED' })">认领</button>
        <template v-else-if="owner">
          <button class="bordered" :disabled="busy || dirty" @click="prepare(false)">退回</button>
          <button v-if="ticket.recipient" class="primary" :disabled="busy || dirty" @click="prepare(true)">转交</button>
        </template>
        <span v-else>{{ ticket.owner ? '由当前处理人办理' : '请联系管理员补充授权' }}</span>
      </div>
      <details>
        <summary>交接记录 · {{ history.length }}</summary>
        <ol>
          <li v-for="item in history" :key="item.revision">
            {{ people[item.actor].name }} {{ operations[item.operation] }}
            {{ item.owner ? '→ ' + people[item.owner].name : '→ 待认领' }}
            · {{ reasons[item.reason] }} <time>{{ date.format(new Date(item.at)) }}</time>
          </li>
        </ol>
      </details>
    </section>

    <section class="assistant">
      <div class="line">
        <h3><MagicStick />{{ ticket.workspace === 'goods' ? '商品核对' : '客服查证' }}</h3>
        <template v-if="owner">
          <select v-model="mode" aria-label="本次运行" :disabled="busy || !!pending">
            <option value="NORMAL">固定响应</option>
            <option value="DISABLED">关闭模型</option>
            <option value="TIMEOUT">模拟超时</option>
          </select>
          <button class="primary" :disabled="busy || !!pending || adoption !== null" @click="start">
            {{ ticket.workspace === 'goods' ? '提取规格' : '拟写答复' }}
          </button>
        </template>
      </div>

      <p v-if="!latest" class="muted">演示仅返回固定样例，不调用真实模型。也可直接填写草稿。</p>
      <template v-else>
        <div role="status" class="line">
          <strong>{{ states[latest.status] }}</strong>
          <span class="muted">调用 {{ latest.calls }} 次 · 模拟费用 {{ latest.cost == null ? '待核实' : latest.cost + ' 单位' }}</span>
          <button v-if="pending && owner" class="bordered" :disabled="busy"
                  @click="emit('submit', { action: 'late', runId: pending.id })">模拟迟到结果</button>
        </div>
        <div v-if="latest.candidate && ['READY', 'LATE'].includes(latest.status)" class="candidate">
          <p>{{ latest.candidate }}</p>
          <p v-if="latest.evidence">依据 · {{ latest.evidence }}（修订 {{ latest.evidenceRevision }}）</p>
          <p v-if="latest.unresolved">待核实 · {{ latest.unresolved }}</p>
          <p v-if="latest.nextStep">下一步 · {{ latest.nextStep }}</p>
          <button v-if="owner && ready?.id === latest.id" class="bordered" :disabled="busy || dirty" @click="useCandidate">带入草稿</button>
          <span v-else-if="latest.id === generation.adoptedRunId">已采纳</span>
          <span v-else-if="latest.status === 'READY' && !ready">草稿或依据已更新，请重新核对。</span>
        </div>
        <details>
          <summary>运行记录 · {{ runs.length }}</summary>
          <ol>
            <li v-for="run in runs" :key="run.id">
              {{ run.template }} · {{ states[run.status] }} · 调用 {{ run.calls }} 次 · 模拟费用 {{ run.cost == null ? '待核实' : run.cost + ' 单位' }}
              <time>{{ date.format(new Date(run.createdAt)) }}</time>
              <p v-if="run.status === 'LATE'">{{ run.candidate }}</p>
            </li>
          </ol>
        </details>
      </template>
    </section>

    <section>
      <div class="line">
        <h3>内部草稿</h3>
        <span v-if="dirty">待保存</span>
        <span v-else-if="generation.version" role="status">已保存 · v{{ generation.version }}{{ generation.adoptedRunId ? ' · 已采纳' : '' }}</span>
      </div>
      <template v-if="owner">
        <textarea v-model="draft" rows="4" aria-label="内部草稿" :disabled="busy" maxlength="4000"
                  placeholder="可手工填写核对结论或拟答。请勿输入真实客户资料。" />
        <p v-if="stale" role="alert">记录已有更新。请保留需要的文字，再恢复最新草稿。</p>
        <div class="line">
          <small>仅内部保存，不发布、不发送</small>
          <button v-if="dirty || stale" class="bordered" :disabled="busy" @click="reset">{{ stale ? '恢复最新草稿' : '取消修改' }}</button>
          <button class="primary" :disabled="busy || stale || !dirty || !draft.trim()"
                  @click="emit('submit', { action: 'save', draft, adoptedRunId: adoption })">
            {{ adoption ? '确认采纳' : '保存草稿' }}
          </button>
        </div>
      </template>
      <p v-else class="read-only">{{ generation.draft || '暂无已保存草稿' }}</p>
    </section>

    <dialog ref="handoff" aria-label="确认交接" @click.self="handoff?.close()">
      <form @submit.prevent="confirm">
        <div class="dialog-head">
          <h2>{{ transfer ? '转交事项' : '退回待认领队列' }}</h2>
          <button type="button" aria-label="关闭" @click="handoff?.close()"><Close /></button>
        </div>
        <div class="review">
          <strong>{{ ticket.id }} · {{ ticket.title }}</strong>
          <p v-if="transfer && ticket.recipient">接手人 · {{ people[ticket.recipient].name }}（{{ people[ticket.recipient].role }}）</p>
          <p v-else>退回后，其他有权限的同事可以认领。</p>
          <label>办理原因
            <select v-model="reason">
              <option value="HANDOFF">{{ reasons.HANDOFF }}</option>
              <option value="CORRECTION">{{ reasons.CORRECTION }}</option>
              <option value="ABSENCE">{{ reasons.ABSENCE }}</option>
            </select>
          </label>
          <p>{{ ticket.next }}</p>
          <button class="primary" :disabled="busy || !owner || (transfer && !ticket.recipient)">
            {{ transfer ? '确认转交' : '确认退回' }}
          </button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.collaboration { display: grid; gap: 18px; padding: 16px 0 30px; overflow-wrap: anywhere; }
.line, h3 { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.line > :first-child { margin-right: auto; }
.line > span, .muted, details, small { color: var(--secondary); font-size: 13px; }
.line h3 svg { color: var(--brand); }
.assistant, .candidate { display: grid; gap: 14px; border-radius: 12px; padding: 16px; background: #f5f8f9; }
.candidate { gap: 7px; background: white; border: 1px solid var(--line); }
.candidate p:first-child { margin-bottom: 5px; font-size: 15px; font-weight: 500; }
.candidate p:not(:first-child), .candidate span { color: var(--secondary); font-size: 13px; }
.bordered, select, textarea { font: inherit; padding: 8px 12px; border-radius: 8px; border: 1px solid #c9d7da; background: white; color: inherit; }
.bordered { color: var(--brand); font-weight: 600; justify-self: start; }
summary { color: var(--brand); cursor: pointer; width: fit-content; }
section:first-child details { margin-top: 8px; }
ol { padding: 0; margin: 0; list-style: none; }
li { padding: 10px 0; border-bottom: 1px solid var(--line); }
time { display: block; margin-top: 2px; }
textarea { margin: 12px 0 8px; width: 100%; display: block; resize: vertical; line-height: 1.7; }
textarea:focus, select:focus-visible { outline: 2px solid var(--brand); }
.read-only { white-space: pre-wrap; margin-top: 12px; }
[role="alert"] { margin-bottom: 10px; color: #9d3416; }
.review { display: grid; gap: 16px; padding: 22px; }
.review select { display: block; margin-top: 8px; width: 100%; }
.review button { justify-self: end; }
@media (max-width: 520px) {
  .assistant { padding: 12px; }
  .assistant .line h3 { width: 100%; }
  .line small { width: 100%; }
}
</style>
