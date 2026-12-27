<script setup lang="ts">
import { computed, ref, shallowRef } from 'vue'
import { blank, fromFile, kinds, manual, media, methods, place, purposes, ranges,
  type Evidence, type Input, type Item, type Listing, type Target } from './display'

const props = defineProps<{ shop: Listing, item?: Item, busy: boolean, suggestion?: Target | null }>()
const emit = defineEmits<{ save: [input: Input], cancel: [] }>()
const goal = ref(props.suggestion
  ? { ...props.suggestion, location: { ...props.suggestion.location } }
  : blank(props.shop))
const proof = ref(manual(props.shop, props.item?.target ?? goal.value))
const location = computed(() => props.item ? proof.value.location : goal.value.location)
const imported = shallowRef<Evidence>()
const fileError = ref('')
const reading = ref(false)
const checked = ref(false)
const mismatch = computed(() => {
  if (!props.item) return ''
  const row = imported.value ?? proof.value
  const item = props.item.target
  if (row.mapping !== props.shop.mapping || row.market !== props.shop.market) return '店铺或市场不符'
  if (row.sku !== props.shop.sku || row.variant !== props.shop.variant) return '商品或款式不符'
  if (row.locale !== item.locale || row.location.kind !== item.location.kind || row.location.slot !== item.location.slot
      || (row.location.region ?? '') !== (item.location.region ?? '')) return '语言或位置不符'
  return ''
})
const timeHint = '2026-12-12T11:00:00+09:00'
const timePattern = '[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(:[0-9]{2})?(Z|[+\\-][0-9]{2}:[0-9]{2})'

async function readFile(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0]
  fileError.value = ''
  imported.value = undefined
  checked.value = false
  if (!file) return
  reading.value = true
  try {
    imported.value = await fromFile(file)
  } catch {
    fileError.value = '文件未导入。请检查 JSON、来源与位置字段，文件需小于等于 16 KB。'
  } finally {
    reading.value = false
  }
}

function submit() {
  if (props.busy || reading.value || fileError.value || mismatch.value || !checked.value) return
  if (!props.item) {
    const target = { ...goal.value }
    if (target.goal === 'CURRENT') {
      delete target.operation
      delete target.changedAt
    }
    emit('save', { action: 'CREATE', target })
    return
  }
  const evidence = { ...(imported.value ?? proof.value) }
  if (!imported.value && evidence.kind !== 'OBSERVATION') {
    delete evidence.coverage
    delete evidence.value
  }
  emit('save', { action: 'RECORD', targetId: props.item.id, evidence })
}
</script>

<template>
  <form class="capture" @submit.prevent="submit">
    <div class="group">
      <h2>{{ item ? '登记一份证据' : '登记核验位置' }}</h2>
      <button class="minor" type="button" :disabled="busy" @click="emit('cancel')">取消</button>
    </div>
    <p class="muted">仅用获准的合成资料。时间须含时区，例如 {{ timeHint }}。这里只记录证据，不会发布内容。</p>
    <template v-if="!item">
      <div class="pair">
        <label>核验目标<select v-model="goal.goal">
          <option v-for="(name, key) in purposes" :key="key" :value="key">{{ name }}</option>
        </select></label>
        <label>目标语言<input v-model.trim="goal.locale" required maxlength="35"></label>
        <label>目标修订<input v-model.trim="goal.revision" required maxlength="120" placeholder="资料版号或素材指纹"></label>
        <label>应显示的值<input v-model.trim="goal.expected" required maxlength="500" placeholder="按争议片段原样比较"></label>
        <template v-if="goal.goal !== 'CURRENT'">
          <label>变更操作号<input v-model.trim="goal.operation" required maxlength="120"></label>
          <label>变更时间<input v-model.trim="goal.changedAt" required :placeholder="timeHint" :pattern="timePattern"></label>
        </template>
      </div>
      <label>核对依据<input v-model.trim="goal.basis" required maxlength="300" placeholder="获准依据的版本与片段"></label>
    </template>
    <template v-else>
      <label>导入来源文件（可选）<input type="file" accept=".json,application/json" :disabled="busy || reading" @change="readFile"></label>
      <p v-if="fileError" role="alert">{{ fileError }}</p>
      <div v-if="imported" class="paste">
        <strong>{{ kinds[imported.kind] }} · {{ methods[imported.method] }}</strong>
        <p>{{ imported.mapping }} · {{ imported.market }} · {{ imported.locale }} · {{ imported.sku }} · {{ imported.variant }}</p>
        <p>{{ place(imported.location) }} · {{ imported.observedRevision || '未指认修订' }} · {{ imported.operation || '无操作号' }}</p>
        <p>{{ imported.source }} · {{ imported.event }} · {{ imported.sourceRevision }} · {{ imported.reference }}</p>
        <p>观察 {{ imported.observedAt || '缺时间' }} · 收件 {{ imported.receivedAt }}</p>
        <p v-if="imported.coverage">{{ ranges[imported.coverage] }} · {{ imported.value || '无所见值' }}</p>
      </div>
      <template v-else>
        <p class="muted">可选用单条 JSON 原始记录，或在下方逐项核对。转写只能比对文字，口头描述仅留线索。</p>
        <div class="pair">
          <label>记录类型<select v-model="proof.kind">
            <option v-for="(name, key) in kinds" :key="key" :value="key">{{ name }}</option>
          </select></label>
          <label>核对方式<select v-model="proof.method">
            <option value="MANUAL">人工核对</option><option value="TRANSCRIPT">已有转写</option><option value="ORAL">口头线索</option>
          </select></label>
          <label>证据来源<input v-model.trim="proof.source" required maxlength="120"></label>
          <label>来源事件号<input v-model.trim="proof.event" required maxlength="120"></label>
          <label>来源修订<input v-model.trim="proof.sourceRevision" required maxlength="120"></label>
          <label>原件位置<input v-model.trim="proof.reference" :required="proof.method !== 'ORAL'" maxlength="300"></label>
          <label>实见修订<input v-model.trim="proof.observedRevision" maxlength="120" placeholder="无法识别请留空"></label>
          <label>对应操作号<input v-model.trim="proof.operation" maxlength="120" placeholder="无关联请留空"></label>
          <label>观察时间<input v-model.trim="proof.observedAt" :pattern="timePattern" placeholder="缺失时留空，不用收件时间代替"></label>
          <label>收件时间<input v-model.trim="proof.receivedAt" required :placeholder="timeHint" :pattern="timePattern"></label>
          <template v-if="proof.kind === 'OBSERVATION'">
            <label>覆盖范围<select v-model="proof.coverage">
              <option v-for="(name, key) in ranges" :key="key" :value="key">{{ name }}</option>
            </select></label>
            <label>所见值<input v-model.trim="proof.value" maxlength="500" :required="proof.coverage === 'CLEAR'"></label>
          </template>
          <label>实见店铺映射<input v-model.trim="proof.mapping" required></label>
          <label>实见市场<input v-model.trim="proof.market" required></label>
          <label>实见商品编号<input v-model.trim="proof.sku" required></label>
          <label>实见款式<input v-model.trim="proof.variant" required></label>
          <label>实见语言<input v-model.trim="proof.locale" required></label>
        </div>
      </template>
    </template>
    <div v-if="!imported" class="pair">
      <label>位置类型<select v-model="location.kind" @change="location.region = null">
        <option v-for="(name, key) in media" :key="key" :value="key">{{ name }}</option>
      </select></label>
      <label>位置标识<input v-model.trim="location.slot" required maxlength="120" placeholder="字段名、图号、片段或问答编号"></label>
      <label v-if="location.kind === 'IMAGE'" class="wide">原图区域（左、上、宽、高，像素）
        <input v-model.trim="location.region" required placeholder="40,80,310,90" pattern="[0-9]+,[0-9]+,[1-9][0-9]*,[1-9][0-9]*">
      </label>
      <label v-if="location.kind === 'SUBTITLE'" class="wide">字幕起止（毫秒，结束点不含）
        <input v-model.trim="location.region" required placeholder="1500,3700" pattern="[0-9]+,[0-9]+">
      </label>
    </div>
    <label class="group"><input v-model="checked" type="checkbox" required>已核对来源、适用范围和位置</label>
    <p v-if="mismatch" role="alert">{{ mismatch }}，请切换到对应的核验位置，原件不会存入这里。</p>
    <button class="primary" :disabled="busy || reading || !!fileError || !!mismatch || !checked">
      {{ item ? '保存证据' : '保存核验位置' }}
    </button>
  </form>
</template>
