<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { ArrowLeft, ArrowRight } from '@element-plus/icons-vue'
import type { Task } from '../desk/model'
import OffsetInput from '../facts/OffsetInput.vue'
import { uses } from '../facts/review'
import { languages, type Directory, type Question, type Result } from './advice'
import AnswerResult from './AnswerResult.vue'
import './advice.css'

const props = defineProps<{
  task: Task, busy: boolean, returnUrl: string, reviewUrl: string,
  load: () => Promise<Directory | undefined>,
  ask: (question: Question) => Promise<Result | undefined>,
}>()
const directory = shallowRef<Directory>()
const loadFailed = ref(false)
const mapping = ref('')
const listing = computed(() => directory.value?.listings.find(l => l.mapping === mapping.value))
const historical = computed(() => listing.value?.market === 'HISTORY')
const examples = computed(() => listing.value?.variant === '盒装' ? ['2 盒', '1 盒', '两盒'] : ['35 mm', '35.1 mm', '4 cm', '35'])
const use = ref<Question['use']>('CURRENT')
const proof = ref('')
const proofs = computed(() => directory.value?.proofs.filter(p => p.mapping === mapping.value) ?? [])
const locale = ref<Question['locale']>('zh-CN')
const replay = ref(false)
const at = ref('')
const text = ref('')
const maxLength = 500
const question = computed<Question>(() => ({
  mapping: mapping.value, use: use.value, proofId: use.value === 'OWNED' ? proof.value || null : null,
  at: replay.value ? at.value : null, locale: locale.value, text: text.value,
}))
const result = shallowRef<Result>()
const waiting = ref(false)
const failed = ref(false)
const ready = computed(() => !!listing.value && !props.busy && !waiting.value && !!text.value.trim() &&
  text.value.length <= maxLength && (!replay.value || !!at.value))

let loaded: Task | undefined
watch([() => props.task, () => props.busy], async ([task, busy]) => {
  if (loaded === task) return
  directory.value = undefined
  loadFailed.value = false
  result.value = undefined
  proof.value = ''
  failed.value = false
  if (busy) return
  loaded = task
  const data = await props.load()
  if (props.task !== task) return
  directory.value = data
  loadFailed.value = !data
  if (!listing.value) mapping.value = data?.listings[0]?.mapping ?? ''
}, { immediate: true })

watch(mapping, () => {
  use.value = historical.value ? 'HISTORY' : 'CURRENT'
  proof.value = ''
  text.value = examples.value[0]!
})
watch(use, () => { proof.value = '' })
watch(question, () => {
  result.value = undefined
  failed.value = false
})

async function preview() {
  if (!ready.value) return
  const submitted = question.value
  const task = props.task
  result.value = undefined
  waiting.value = true
  failed.value = false
  try {
    const answer = await props.ask(submitted)
    if (task !== props.task || submitted !== question.value) return
    const basis = answer?.basis
    if (basis?.mapping === submitted.mapping && basis.use === submitted.use && basis.proofId === submitted.proofId) {
      result.value = answer
    } else failed.value = true
  } finally {
    waiting.value = false
  }
}
</script>

<template>
  <main class="answer-desk">
    <div class="bounds">
      <header>
        <a :href="returnUrl"><ArrowLeft />返回原事项</a>
        <a :href="reviewUrl">审定与供货<ArrowRight /></a>
        <span>{{ task.id }} · {{ task.title }}</span>
      </header>
      <div class="title">
        <h1>员工试问</h1>
        <span>仅供内部核对，不会向顾客发送消息。</span>
      </div>
      <p v-if="loadFailed" role="status">未能读取商品，请刷新事项后重试。</p>
      <p v-else-if="!directory" role="status">正在读取可试问的商品…</p>
      <p v-else-if="!listing" role="status">暂无可试问的商品，请核对店铺授权。</p>
      <div v-else class="panels">
        <form autocomplete="off" @submit.prevent="preview">
          <fieldset :disabled="busy || waiting">
            <label>店铺映射
              <select v-model="mapping" aria-label="店铺映射">
                <option v-for="l in directory.listings" :key="l.mapping" :value="l.mapping">
                  {{ l.mapping }} · {{ l.market }} · {{ l.sku }} · {{ l.variant }}
                </option>
              </select>
            </label>
            <div class="pair">
              <label>查询情形
                <select v-model="use" aria-label="查询情形" :disabled="historical">
                  <template v-for="(name, code) in uses" :key="code">
                    <option v-if="historical === (code === 'HISTORY')" :value="code">{{ name }}</option>
                  </template>
                </select>
              </label>
              <label>拟答语言
                <select v-model="locale" aria-label="拟答语言">
                  <option v-for="(language, code) in languages" :key="code" :value="code">{{ language }}</option>
                </select>
              </label>
            </div>
            <template v-if="use === 'OWNED'">
              <label>实物证明
                <select v-model="proof" aria-label="实物证明">
                  <option value="">暂无证明</option>
                  <option v-for="p in proofs" :key="p.id" :value="p.id">{{ p.label }}</option>
                </select>
              </label>
              <p>缺少订单行或实物标签时，可先试问，查看需要补充的信息。</p>
            </template>
            <label>试问内容
              <textarea v-model="text" aria-label="试问内容" rows="3" required :aria-invalid="text.length > maxLength"
                        placeholder="仅用合成问题或获准样本，请勿填写顾客资料。" />
            </label>
            <p v-if="text.length > maxLength" role="alert" class="attention">内容过长，请缩短到 {{ maxLength }} 个字符以内。</p>
            <div class="examples">
              <span>快填</span>
              <button v-for="sample in examples" :key="sample" type="button" @click="text = sample">{{ sample }}</button>
            </div>
            <label class="replay">
              <input v-model="replay" type="checkbox" aria-label="指定回放时间" />指定回放时间
            </label>
            <OffsetInput v-if="replay" v-model="at" label="回放时间" />
            <p v-else>按服务器当前时间查询已审定的依据。</p>
            <button type="submit" class="primary" :disabled="!ready">预览拟答</button>
          </fieldset>
        </form>
        <div>
          <p role="status" class="feedback">
            <template v-if="waiting">正在核对依据…</template>
            <template v-else-if="failed">未取得匹配的依据，请检查试问条件和授权。</template>
            <template v-else-if="result">{{ replay ? '员工回放' : '已完成核对' }} · {{ historical ? '仅供内部查看' : languages[locale] }}</template>
            <template v-else-if="historical">历史款仅供内部核对，不提供公开拟答。</template>
            <template v-else>使用合成问题或获准样本试问，查看拟答、追问和内部依据。</template>
          </p>
          <AnswerResult v-if="result" :result="result" :locale="locale" :review-url="reviewUrl"
                        :proof-label="proofs.find(p => p.id === proof)?.label" />
        </div>
      </div>
    </div>
  </main>
</template>
