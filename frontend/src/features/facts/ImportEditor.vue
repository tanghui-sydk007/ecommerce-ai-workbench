<script setup lang="ts">
import { computed, onUnmounted, reactive, ref } from 'vue'
import { Upload } from '@element-plus/icons-vue'
import { attributes, examples, header, levels, timeline, type Format, type Row, type Submission } from './imports'

const props = defineProps<{ version: number, busy: boolean, retry?: Row, canCancel: boolean }>()
const emit = defineEmits<{ submit: [input: Submission], cancel: [] }>()
const baseVersion = props.version
const format = ref<Format>(props.retry ? 'MANUAL' : 'CSV')
const name = ref('')
const text = ref('')
const fileError = ref('')
const reading = ref(false)
const mapping = ref('')
const form = reactive({
  record: props.retry?.recordKey ?? '', sku: props.retry?.sku ?? '', variant: props.retry?.variant ?? '',
  lot: props.retry?.lot ?? '', attribute: props.retry?.attribute ?? 'thickness',
  value: props.retry?.rawValue ?? '', unit: props.retry?.unit ?? '', level: props.retry?.level ?? 'product',
  qualifiers: props.retry?.qualifiers ?? '',
})
const names = { CSV: '商品资料.csv', TEXT: '商品说明.txt', MANUAL: '手工录入.csv' }
const content = computed(() => {
  if (format.value !== 'MANUAL') return text.value
  const { record, sku, variant, lot, attribute, value, unit, level, qualifiers } = form
  const columns = mapping.value ? header.replace('sku,variant', 'mapping') : header
  const product = mapping.value ? [mapping.value] : [sku, variant]
  const fields = [record, ...product, lot, attribute, value, unit, level, qualifiers]
  return columns + '\n' + fields.map(field => /[,"\n\r]/.test(field) ? '"' + field.replaceAll('"', '""') + '"' : field).join(',')
})
const problem = computed(() => {
  if (baseVersion !== props.version) return '同事已更新资料，请取消当前输入，核对最新批次后再提交。'
  if (fileError.value) return fileError.value
  if (content.value.includes('\0')) return '请使用不含空字符的纯文本资料。'
  if (format.value === 'MANUAL' && content.value.length - content.value.indexOf('\n') - 1 > 4000) return '每条记录最多 4,000 字符。'
  if (content.value.length > 64000) return '资料超过 64,000 字符，请分批导入。'
  if (name.value.includes('/') || name.value.includes('\\') || name.value.length > 120) return '请使用不含路径且最多 120 字的名称。'
  return ''
})
const canSubmit = computed(() => !props.busy && !reading.value && !problem.value &&
  (format.value === 'MANUAL' ? form.attribute && form.record.trim() && form.value.trim() : text.value.trim()))

function fill(change = false) {
  if (format.value === 'MANUAL') return
  if (change) format.value = 'CSV'
  name.value = change ? '换批样例.csv' : names[format.value]
  text.value = change ? timeline : examples[format.value]
  fileError.value = ''
}

// Read one local file for review. Only the form submit sends its contents.
let reader: FileReader | undefined
onUnmounted(() => reader?.abort())
function readFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  input.value = ''
  name.value = file.name
  text.value = ''
  fileError.value = ''
  if (!/\.(csv|txt)$/i.test(file.name) || file.size > 3 * 64000 + 3) {
    fileError.value = '请选择不超过 64,000 字符的 UTF-8 CSV 或 TXT 文件。'
    return
  }
  format.value = /\.csv$/i.test(file.name) ? 'CSV' : 'TEXT'
  reading.value = true
  reader = new FileReader()
  reader.onload = () => {
    try {
      text.value = new TextDecoder('utf-8', { fatal: true }).decode(reader!.result as ArrayBuffer)
    } catch {
      fileError.value = '无法读取文件，请转换为 UTF-8 编码。'
    }
  }
  reader.onerror = () => { fileError.value = '文件读取失败，请重新选择。' }
  reader.onloadend = () => { reading.value = false }
  reader.readAsArrayBuffer(file)
}

function submit() {
  if (!canSubmit.value) return
  emit('submit', {
    requestId: crypto.randomUUID(), version: baseVersion, fileName: name.value.trim() || names[format.value],
    content: content.value, format: format.value, retryOf: props.retry?.id ?? null,
  })
}
</script>

<template>
  <form @submit.prevent="submit">
    <h2>{{ retry ? '单行补交' : '导入资料' }}</h2>
    <p v-if="retry" class="original">第 {{ retry.line }} 行 · {{ retry.raw }}</p>
    <fieldset :disabled="reading || busy">
      <div class="pair">
        <label v-if="!retry">导入格式
          <select v-model="format" @change="fileError = ''">
            <option value="CSV">CSV 表格</option>
            <option value="TEXT">文本说明</option>
            <option value="MANUAL">手工录入</option>
          </select>
        </label>
        <label>资料名称<input v-model="name" :placeholder="names[format]" /></label>
      </div>
      <template v-if="format !== 'MANUAL'">
        <div class="toolbar">
          <label class="file">
            <Upload />选择文件
            <input type="file" aria-label="选择文件" accept=".txt,.csv,text/plain,text/csv" @change="readFile" />
          </label>
          <button type="button" @click="fill()">填入样例</button>
          <button type="button" @click="fill(true)">填入换批样例</button>
          <span>UTF-8 · 最多 200 行数据</span>
        </div>
        <textarea v-model="text" aria-label="资料内容" rows="7" spellcheck="false" @input="fileError = ''"
                  :placeholder="format === 'CSV' ? header : '记录编号 | 已有映射 | 批次 | 原文'" />
        <p v-if="format === 'TEXT'">每条记录占一行。批次未知时保留两侧的分隔符。</p>
        <details>
          <summary>查看已有映射与格式</summary>
          <p>已有渠道编号可替代表格中的 SKU 和款式。文本说明的第二列填写相同编号。</p>
          <p>L-US / L-JP → CABLE-01 B 款　 H-A → CABLE-01 A 款　 L-BOX → REFILL-01 盒装</p>
          <code>record,mapping,lot,attribute,value,unit,level,qualifiers</code>
        </details>
      </template>
      <div v-else class="manual">
        <label>记录编号<input v-model="form.record" maxlength="100" required /></label>
        <label>已有映射
          <select v-model="mapping">
            <option value="">填写 SKU 和款式</option>
            <option value="L-US">L-US · CABLE-01 B 款</option>
            <option value="L-JP">L-JP · CABLE-01 B 款</option>
            <option value="H-A">H-A · CABLE-01 A 款</option>
            <option value="L-BOX">L-BOX · REFILL-01 盒装</option>
          </select>
        </label>
        <template v-if="!mapping">
          <label>SKU<input v-model="form.sku" maxlength="100" placeholder="未确认可留空" /></label>
          <label>款式<input v-model="form.variant" maxlength="64" /></label>
        </template>
        <label>批次<input v-model="form.lot" maxlength="64" /></label>
        <label>属性
          <select v-model="form.attribute" required>
            <option v-if="!form.attribute" value="" disabled>请选择属性</option>
            <option v-else-if="!attributes.has(form.attribute)" :value="form.attribute">
              {{ form.attribute === 'note' ? '原文待核' : form.attribute + '（待核）' }}
            </option>
            <option v-for="[id, label] in attributes" :key="id" :value="id">{{ label }}</option>
          </select>
        </label>
        <label>原始值<input v-model="form.value" required /></label>
        <label>单位<input v-model="form.unit" placeholder="例如 mm" /></label>
        <label>计量层级
          <select v-model="form.level">
            <option value="">未确定</option>
            <option v-if="form.level && !levels.has(form.level)" :value="form.level">{{ form.level }}（待核）</option>
            <option v-for="[id, label] in levels" :key="id" :value="id">{{ label }}</option>
          </select>
        </label>
        <label>限定条件<input v-model="form.qualifiers" /></label>
      </div>
    </fieldset>
    <p v-if="problem" role="alert">{{ problem }}</p>
    <div class="toolbar">
      <span>仅导入合成资料，请勿填写真实客户信息。</span>
      <button v-if="canCancel" type="button" :disabled="busy" @click="emit('cancel')">取消</button>
      <button class="primary" :disabled="!canSubmit">{{ retry ? '确认补交' : '确认导入' }}</button>
    </div>
  </form>
</template>

<style scoped>
form { display: grid; min-width: 0; gap: 16px; border: 1px solid var(--line); border-radius: 12px; padding: clamp(14px, 2vw, 24px); }
fieldset { display: grid; gap: 12px; border: 0; padding: 0; margin: 0; min-width: 0; }
.toolbar, .pair { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
.pair label { flex: 1 0 140px; }
label { display: grid; gap: 6px; min-width: 0; font-weight: 500; }
.manual { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(206px,100%),1fr)); gap: 14px; }
.file, .toolbar button:not(.primary), summary { color: var(--brand); font-weight: 600; cursor: pointer; }
.file { position: relative; display: inline-flex; align-items: center; padding: 7px 10px; border-radius: 7px; border: 1px solid var(--line); }
.file:focus-within { outline: 2px solid currentColor; }
.file input { position: absolute; inset: 0; opacity: 0; padding: 0; cursor: pointer; }
.toolbar span, details, p { font-size: 13px; color: var(--secondary); }
.toolbar span { margin-right: auto; }
input, select, textarea { width: 100%; min-width: 0; border: 1px solid #c9d7da; border-radius: 7px; padding: 8px 10px; font: inherit; color: inherit; font-weight: 400; background: white; }
textarea { resize: vertical; font: 13px/1.7 ui-monospace, monospace; }
textarea:focus, select:focus-visible { outline: 2px solid var(--brand); }
[role=alert] { color: #92320d; }
.original { white-space: pre-wrap; }
details p { margin: 8px 0; }
</style>
