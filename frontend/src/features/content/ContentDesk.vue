<script setup lang="ts">
import { computed, inject, onUnmounted, reactive, ref, shallowRef, watch } from 'vue'
import { ArrowLeft, ArrowRight, Download } from '@element-plus/icons-vue'
import type { Task } from '../desk/model'
import { displayKey } from './display'
import CopyEditor from './CopyEditor.vue'
import CheckReport from './CheckReport.vue'
import CutoverPanel from './CutoverPanel.vue'
import DisplayDesk from './DisplayDesk.vue'
import { actorName, copy, CopySession, fields, openShop, positions, same, savedEdit, targets, validLine, when, type Edit, type Change, type Delivery,
  type Checklist, type Draft, type Field, type Run, type ShopRead, type State } from './content'
import './content.css'

const props = defineProps<{
  task: Task, editable: boolean, busy: boolean, returnUrl: string, reviewUrl?: string,
  load: (mapping?: string, change?: Change) => Promise<ShopRead<State>>,
  checklist?: () => Promise<Checklist | undefined>,
  session?: CopySession,
  observationUrl?: string, initialMapping?: string, imageUrl?: string,
  download: (mapping: string, id: string, name: string) => Promise<boolean>,
}>()

const emit = defineEmits<{ recheck: [] }>()
const session = reactive(props.session ?? new CopySession())
const edits = session.edits
const state = shallowRef<State>()
const display = inject(displayKey, null)
const inspecting = ref(false)
const comparing = ref(false)
const inspectedShop = ref('')
// Reviewers share the shop preference, never the editor's in-memory draft.
const canEdit = computed(() => !!state.value && writable(state.value))
const edit = computed(() => state.value && (canEdit.value ? edits.get(state.value.mapping) : savedEdit(state.value)))
const dirty = computed(() => !!edit.value && !same(edit.value.base, edit.value.draft))
const stale = computed(() => !!edit.value && edit.value.version !== state.value?.draftVersion)
const pending = ref(false)
const busy = computed(() => props.busy || pending.value)
const notice = ref('')
const error = ref('')
function name(id: string) {
  return state.value ? actorName(state.value, id) : '经授权人员'
}
const historyLink = computed(() => {
  const mapping = inspecting.value && inspectedShop.value ? inspectedShop.value : session.mapping
  return props.reviewUrl && mapping
    ? props.reviewUrl + '&mapping=' + encodeURIComponent(mapping) + '&history=1'
    : props.reviewUrl
})
const confirmation = ref<HTMLDialogElement>()
let reviewing: Pick<State, 'mapping' | 'version' | 'draftVersion'> | undefined
const eligible = computed(() => !!state.value?.draft && !!state.value.report && !state.value.report.blocked
  && !state.value.report.lines.some(line => line.status === 'BLOCK'))
const current = computed(() => eligible.value && !dirty.value && !stale.value)
const pendingReview = computed(() => state.value?.requiresReview && !state.value.confirmed)
const canReview = computed(() => pendingReview.value && state.value?.canConfirm)
const released = computed(() => state.value?.exportReady && !pendingReview.value)
let turn = 0
let loaded: Task | undefined

function writable(next: State) {
  return props.editable && next.editableShops.includes(next.mapping)
}

function reset(next: State) {
  if (writable(next)) edits.set(next.mapping, savedEdit(next))
}

function accept(next: State) {
  if (!props.session) session.observe(next)
  if (!next.listings.some(listing => listing.mapping === next.mapping)) {
    state.value = undefined
    error.value = '当前店铺不可见，请联系管理员核对授权。'
    return
  }
  const local = edits.get(next.mapping)
  if (!local || same(local.base, local.draft) || same(local.draft, copy(next.draft))) reset(next)
  session.mapping = next.mapping
  state.value = next
}

function rebase() {
  if (!canEdit.value || !state.value || !edit.value) return
  const local = edit.value.draft
  reset(state.value)
  edit.value.draft = local
}

function replace(draft: Draft) {
  if (canEdit.value && edit.value) {
    edit.value.draft = draft
    edit.value.selection = undefined
  }
}

function adopt(run: Run, keys: Field[]) {
  const local = edit.value
  if (!local || !run.draft || run.status !== 'READY' || busy.value || stale.value || !canEdit.value) return
  if (local.selection?.id !== run.id) local.selection = { id: run.id, keys: [] }
  for (const key of keys) {
    local.draft[key] = run.draft[key]
    if (!local.selection.keys.includes(key)) local.selection.keys.push(key)
  }
}

function adoption(snapshot: State, local: Edit) {
  const selected = local.selection
  if (!selected) return null
  const source = snapshot.runs.find(run => run.id === selected.id && run.status === 'READY')?.draft
  return source && selected.keys.some(key => source[key] && source[key] === local.draft[key]) ? selected.id : null
}

async function read(mapping?: string, mode: 'resume' | 'exact' = 'resume') {
  const request = ++turn
  pending.value = true
  error.value = ''
  notice.value = ''
  confirmation.value?.close()
  // Remember the user's choice before the read. Display only a confirmed response.
  if (mapping) session.mapping = mapping
  if (mapping !== state.value?.mapping) state.value = undefined
  try {
    const result = mode === 'exact' ? await props.load(mapping)
      : await openShop(props.load, mapping, () => request === turn)
    if (request !== turn) return
    if (result && (mode === 'resume' || result.mapping === mapping)) {
      accept(result)
      if (mapping && mapping !== result.mapping) notice.value = '原店铺已不可用，已返回' + targets[result.mapping] + '。'
    } else {
      state.value = undefined
      error.value = '未能读取文案，请刷新并核对当前权限。'
    }
  } finally {
    if (request === turn) pending.value = false
  }
}

function returnToDraft(mapping = session.mapping) {
  if (busy.value) return
  // A transfer and a later claim can leave the same owner and editable shops.
  // Re-enter through the desk so only the current assignment can restore edits.
  session.mapping = mapping
  emit('recheck')
}

function toggleInspection() {
  if (busy.value) return
  if (!inspecting.value) {
    inspecting.value = true
    return
  }
  returnToDraft()
}

function limitShops(visible: string[]) {
  if (!props.session) session.limitTo(visible)
  if (comparing.value && !session.mapping) {
    state.value = undefined
    session.mapping = visible[0]
  }
}

watch([() => props.task, () => props.busy, () => props.editable], ([task, isBusy, editable], [, , wasEditable]) => {
  if (loaded && (loaded.id !== task.id || loaded.owner !== task.owner || editable !== wasEditable)) {
    ++turn
    if (loaded.id !== task.id || loaded.owner !== task.owner) session.limitTo([])
    else session.limitEdits([])
    confirmation.value?.close()
    state.value = undefined
    loaded = undefined
  }
  if (isBusy || loaded === task) return
  state.value = undefined
  inspecting.value = false
  comparing.value = false
  loaded = task
  void read(session.mapping ?? props.initialMapping)
}, { immediate: true })
onUnmounted(() => {
  ++turn
  reviewing = undefined
})

function switchStore(event: Event) {
  if (!busy.value) void read((event.target as HTMLSelectElement).value, 'exact')
}
function review() {
  if (!state.value || !canReview.value || !current.value || busy.value) return
  const { mapping, version, draftVersion } = state.value
  reviewing = { mapping, version, draftVersion }
  confirmation.value?.showModal()
}
async function submit(operation: Change['operation'], runId?: string) {
  const snapshot = state.value
  const local = edit.value
  if (busy.value || !snapshot || !local) return
  if (operation !== 'CONFIRM' && (operation === 'EXPORT' ? !props.editable : !canEdit.value)) return
  if ((operation === 'GENERATE' || operation === 'TIMEOUT') && snapshot.generationBlock) return
  if (operation === 'SAVE' && (!dirty.value || stale.value || !local.draft.title.trim() ||
    !positions.every(key => validLine(local.draft[key])))) return
  if (operation === 'CONFIRM' && (reviewing?.mapping !== snapshot.mapping || session.mapping !== snapshot.mapping ||
    reviewing.version !== snapshot.version || reviewing.draftVersion !== snapshot.draftVersion ||
    !confirmation.value?.open || !current.value || !canReview.value)) return
  if (operation === 'EXPORT' && (!current.value || !released.value)) return
  if (operation === 'LATE' && !snapshot.runs.some(r => r.id === runId && r.status === 'TIMEOUT')) return
  const request = ++turn
  const saving = operation === 'SAVE'
  const input: Change = {
    requestId: crypto.randomUUID(), mapping: snapshot.mapping, version: snapshot.version, operation,
    ...(saving && { assignmentRevision: snapshot.assignmentRevision }),
    draft: saving ? copy(local.draft) : null, runId: saving ? adoption(snapshot, local) : runId ?? null,
  }
  pending.value = true
  notice.value = ''
  error.value = ''
  confirmation.value?.close()
  try {
    const localSave = props.session ? undefined : session.saving(input)
    const result = await props.load(snapshot.mapping, input)
    if (result) localSave?.(result)
    if (request !== turn) return
    if (!result || result.mapping !== snapshot.mapping) {
      error.value = operation === 'GENERATE' ? '生成未完成。请先审定现售批次的完整厚度范围与供货依据。'
        : '操作未完成。请先核对最新稿件与权限。'
      return
    }
    accept(result)
    notice.value = {
      GENERATE: '候选已生成，请逐段核对。',
      SAVE: '已保存并校验 v' + result.draftVersion,
      CONFIRM: '已确认 v' + result.draftVersion,
      EXPORT: '本地文件已生成，需人工转录。',
      TIMEOUT: '本次生成超时，手工稿保留。',
      LATE: '迟到结果仅供对比，未改动手工稿。',
    }[operation]
  } finally {
    if (request === turn) pending.value = false
  }
}

async function downloadFile(item: Delivery) {
  const snapshot = state.value
  if (busy.value || !snapshot || !item.available || item.affectedFields.length || !released.value ||
    !eligible.value || item.draftVersion !== snapshot.draftVersion) return
  const request = ++turn
  pending.value = true
  notice.value = ''
  error.value = ''
  try {
    const ok = await props.download(snapshot.mapping, item.id, item.name)
    if (request !== turn) return
    // Reload the server's delivery record. A browser download request alone does not prove receipt.
    await read(snapshot.mapping, 'exact')
    if (turn !== request + 1 || !state.value) return
    if (ok) notice.value = '已请求下载。文件需人工转录，请检查浏览器的下载记录。'
    else error.value = '本次无法下载，请核对最新稿件、依据和授权。'
  } finally {
    if (request === turn) pending.value = false
  }
}
</script>

<template>
  <main class="content-desk">
    <div class="bounds">
      <header class="group">
        <a :href="returnUrl"><ArrowLeft />返回原事项</a>
        <a v-if="historyLink" :href="historyLink">审定与供货<ArrowRight /></a>
        <button v-if="checklist && reviewUrl && (state || comparing) && !inspecting" class="outline" :disabled="busy"
                @click="comparing ? returnToDraft() : comparing = true">
          {{ comparing ? '返回文案与交付' : '换批清单' }}
        </button>
        <button v-if="display && reviewUrl && state && !comparing" class="outline" :disabled="busy" @click="toggleInspection">
          {{ inspecting ? '返回文案与交付' : '页面与素材核验' }}
        </button>
        <span>{{ task.id }} · {{ task.title }}</span>
      </header>
      <CutoverPanel :image-url="imageUrl" v-if="comparing && checklist && reviewUrl" :busy="busy" :load="checklist" :review-url="reviewUrl"
                    @open="returnToDraft" @visible="limitShops" />
      <DisplayDesk v-else-if="inspecting && display && reviewUrl && state" :task="task" :editable="editable"
                   :observation-url="observationUrl"
                   :busy="busy" :initial="state.mapping" :load="display" @shop="inspectedShop = $event" @visible="limitShops" />
      <template v-else>
      <div class="heading group">
        <h1>商品文案与交付</h1>
        <label v-if="state">文案店铺
          <select :value="state.mapping" aria-label="文案店铺" :disabled="busy" @change="switchStore">
            <option v-for="l in state.listings" :key="l.mapping" :value="l.mapping">
              {{ targets[l.mapping] }} · {{ l.sku }} {{ l.variant }}
            </option>
          </select>
        </label>
      </div>
      <p v-if="error" role="alert" class="caution">{{ error }}</p>
      <p v-else-if="notice" role="status" class="success">{{ notice }}</p>
      <p v-if="!state && !error" role="status">正在核对稿件与授权…</p>
      <template v-if="state && edit">
        <p v-if="!canEdit" class="muted">本站稿件只读。有复核权的同事可以确认已保存的版本。</p>
        <p v-if="state.generationBlock" class="caution">{{ state.generationBlock }}
          <a v-if="historyLink" :href="historyLink">查看本站审定与供货</a>
        </p>
        <div class="columns">
          <CopyEditor :key="state.mapping" :model-value="edit.draft" :state="state" :busy="busy" :editable="canEdit"
                      :dirty="dirty" :stale="stale" @submit="submit" @reset="reset(state)" @rebase="rebase"
                      @update:model-value="replace" @adopt="adopt" />
          <div class="right">
            <CheckReport :state="state" :dirty="dirty">
              <div v-if="state.draft" class="group">
                <button v-if="canReview" type="button" class="primary" :disabled="busy || !current" @click="review">复核此版</button>
                <span v-else-if="pendingReview && eligible" class="muted">等待本站文案复核人确认。</span>
                <button v-else-if="editable && released" type="button" class="primary" :disabled="busy || !current" @click="submit('EXPORT')">生成本地文件</button>
                <span v-else-if="editable && eligible" class="muted">当前账号无本站导出权限。</span>
                <span v-if="editable && released" class="muted">需人工转录</span>
              </div>
            </CheckReport>
            <section class="deliveries">
              <h2>交付记录</h2>
              <p class="muted">文件需人工转录，未向渠道发布。每次下载都会重查权限和依据。</p>
              <p v-if="!state.deliveries.length" class="muted">本站暂无交付文件。</p>
              <div v-for="item in state.deliveries" :key="item.id" class="file">
                <strong>{{ item.name }}</strong>
                <p class="muted">{{ targets[state.mapping] }} · v{{ item.draftVersion }} · {{ when(item.at) }}</p>
                <p class="muted">由 {{ name(item.actorId) }} 生成 · {{ item.readers.length ? '服务器已提供给 ' + item.readers.map(name).join('、') : '暂无接收记录' }}</p>
                <div v-if="item.affectedFields.length" class="caution impact">
                  <strong>受影响位置 · {{ item.affectedFields.map(k => fields[k]).join('、') }}</strong>
                  <p>需通知 · {{ [...new Set([item.actorId, ...item.readers])].map(name).join('、') }}</p>
                  <p>尚未发送通知，已下载的副本无法收回。</p>
                </div>
                <details>
                  <summary>导出时的依据 · {{ item.report.ruleVersion }}</summary>
                  <div v-for="line in item.report.lines" :key="line.field">
                    <p>{{ fields[line.field] }} · {{ line.reason }}</p>
                    <p v-for="ref in line.refs" :key="ref.decisionId + ref.lot">
                      {{ ref.lot }} · {{ ref.value }} {{ ref.unit }} · 来源 v{{ ref.sourceVersion }} · 依据修订 {{ ref.evidenceRevision }}
                    </p>
                  </div>
                </details>
                <button v-if="item.available && !item.affectedFields.length && released && eligible && item.draftVersion === state.draftVersion"
                        class="minor" type="button" :disabled="busy" @click="downloadFile(item)"><Download />下载文件</button>
                <p v-else class="blocked">此文件已不可用。请核对当前版本、批准依据与下载权限。</p>
              </div>
            </section>
          </div>
        </div>
        <dialog ref="confirmation" aria-label="复核稿件版本">
          <form @submit.prevent="submit('CONFIRM')">
            <h2>复核 {{ targets[state.mapping] }} · v{{ state.draftVersion }}</h2>
            <p class="muted">本次确认只适用于下列已保存内容。修改后须重新校验。</p>
            <div v-for="line in state.report?.lines" :key="line.field">
              <strong>{{ fields[line.field] }}</strong>
              <p>{{ state.draft?.[line.field] || '未填写' }}</p>
              <p v-if="line.status === 'REVIEW'" class="caution">{{ line.reason }}</p>
            </div>
            <div class="group">
              <button class="outline" type="button" autofocus @click="confirmation?.close()">取消</button>
              <button class="primary" :disabled="busy || !current || !canReview">确认此版</button>
            </div>
          </form>
        </dialog>
      </template>
      </template>
    </div>
  </main>
</template>
