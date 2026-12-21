<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { MagicStick } from '@element-plus/icons-vue'
import { fields, parseDraft, positions, statuses, validLine, when, type Change, type Draft, type Field, type Run, type State } from './content'

const props = defineProps<{ state: State, busy: boolean, editable: boolean, dirty: boolean, stale: boolean }>()
const draft = defineModel<Draft>({ required: true })
const emit = defineEmits<{
  submit: [operation: Change['operation'], id?: string]
  adopt: [run: Run, fields: Field[]]
  reset: []
  rebase: []
}>()
const pasted = ref('')
const importing = ref(false)
const parsed = computed(() => parseDraft(pasted.value))
const chosen = ref('')
const candidate = computed(() => props.state.runs.find(item => item.id === chosen.value) ?? props.state.runs[0])
const pending = computed(() => props.state.runs.find(run => run.status === 'TIMEOUT'))
const ready = computed(() => candidate.value?.status === 'READY' && candidate.value.draft)
const canSave = computed(() => props.dirty && !props.stale && draft.value.title.trim() &&
  positions.every(k => validLine(draft.value[k])))
const language = computed(() => props.state.mapping === 'L-JP' ? 'ja' : 'en')

watch(() => props.state.runs, (runs, prior) => {
  const arrived = runs.findIndex(r => r.status === 'LATE' && prior.some(old => old.id === r.id && old.status === 'TIMEOUT'))
  if (arrived >= 0) chosen.value = arrived ? runs[arrived]!.id : ''
  else if (runs[0]?.id !== prior[0]?.id) chosen.value = ''
})
function paste() {
  if (!parsed.value || !props.editable || props.busy) return
  draft.value = parsed.value
  importing.value = false
  pasted.value = ''
}
function adopt(keys: Field[]) {
  if (props.busy || !props.editable || !candidate.value || !ready.value || props.stale) return
  emit('adopt', candidate.value, keys)
}
</script>

<template>
  <section class="composition">
    <div class="group">
      <h2>文案编辑</h2>
      <span v-if="dirty" class="pill pending">本地未保存</span>
      <span v-else-if="state.draft" class="pill">已保存 v{{ state.draftVersion }}</span>
      <span v-else class="muted">暂无稿件</span>
    </div>
    <div v-if="editable" class="group">
      <button type="button" class="outline" :disabled="busy || stale || !!state.generationBlock" @click="emit('submit', 'GENERATE')"><MagicStick />生成候选</button>
      <button type="button" class="outline" :disabled="busy || stale" :aria-expanded="importing"
              @click="importing = !importing">{{ importing ? '收起粘贴区' : '粘贴人工稿' }}</button>
      <button type="button" class="minor" :disabled="busy || !!pending || stale || !!state.generationBlock" @click="emit('submit', 'TIMEOUT')">模拟超时</button>
    </div>
    <p v-if="editable && !state.draft && !candidate" class="muted">可先手填或粘贴文案。生成候选前，请在审定与供货中核准现售批次的完整厚度范围及出稿用途。</p>
    <div v-if="importing && editable" class="paste">
      <label>人工稿正文
        <textarea v-model="pasted" :disabled="busy" rows="5" aria-label="人工稿正文" :lang="language" />
      </label>
      <p>按标题、卖点、参数、使用限制的顺序粘贴四行。未填写的部分保留空行，填入后会替换编辑区四段。</p>
      <p v-if="pasted && !parsed" role="alert">请填写标题，并确认四行内容每行最多 300 字。</p>
      <button type="button" class="outline" :disabled="busy || !parsed || stale" @click="paste">填入编辑区</button>
    </div>
    <div v-if="stale" class="caution">
      <p>已保存稿更新到 v{{ state.draftVersion }}，本地编辑已保留。请逐段核对下方新版后再继续。</p>
      <div class="group">
        <button class="outline" :disabled="busy" @click="emit('reset')">使用最新保存稿</button>
        <button class="outline" :disabled="busy" @click="emit('rebase')">已核对，继续本地编辑</button>
      </div>
    </div>
    <div v-if="candidate" class="group">
      <select v-model="chosen" aria-label="候选记录" :disabled="busy">
        <option v-for="(run, i) in state.runs" :key="run.id" :value="i ? run.id : ''">
          {{ run.status === 'STALE' && !run.draft ? '依据已变化，候选不可用' : statuses[run.status] }} · {{ when(run.at) }}
        </option>
      </select>
      <button v-if="editable && ready" type="button" class="minor" :disabled="busy || dirty || stale"
              @click="adopt(positions)">采用全部候选</button>
    </div>
    <div v-if="pending" class="group caution">
      生成超时，可以继续手工编辑。迟到结果仅供对比。
      <button v-if="editable" type="button" class="minor" :disabled="busy" @click="emit('submit', 'LATE', pending.id)">模拟迟到</button>
    </div>
    <div v-for="key in positions" :key="key" class="piece" :class="{ split: candidate?.draft }" :data-field="key">
      <div>
        <label>{{ fields[key] }}
          <textarea v-model="draft[key]" :aria-label="fields[key]" :lang="language" :rows="key === 'condition' ? 3 : 2"
                    :readonly="!editable" :disabled="busy" :aria-invalid="!validLine(draft[key])"
                    :placeholder="key === 'title' ? '填写商品款式与标题' : '可留空'" />
        </label>
        <p v-if="!validLine(draft[key])" role="alert">请使用纯文本单行短句，最多 300 字，不含控制字符。</p>
        <p v-if="stale" class="caution">新版 · {{ state.draft?.[key] || '未填写' }}</p>
      </div>
      <div v-if="candidate?.draft" class="proposal" :class="{ differs: candidate.draft[key] !== draft[key] }">
        <div class="group">
          <span>{{ candidate.draft[key] === draft[key] ? '相同' : '候选有差异' }}</span>
          <button v-if="editable && ready && candidate.draft[key]" class="minor" type="button"
                  :disabled="busy || stale || candidate.draft[key] === draft[key]" @click="adopt([key])">采用{{ fields[key] }}</button>
        </div>
        <p :lang="language">{{ candidate.draft[key] || '无候选内容' }}</p>
      </div>
    </div>
    <div v-if="editable" class="group">
      <button type="button" class="primary" :disabled="busy || !canSave" @click="emit('submit', 'SAVE')">保存并校验</button>
      <button v-if="dirty && !stale" type="button" class="minor" :disabled="busy" @click="emit('reset')">撤销本地修改</button>
      <span v-if="dirty && !draft.title.trim()" role="status">请填写标题。</span>
    </div>
    <p class="muted">候选为固定示例。每段限一行，保存后会重新检查整稿，原确认不再适用。</p>
  </section>
</template>
