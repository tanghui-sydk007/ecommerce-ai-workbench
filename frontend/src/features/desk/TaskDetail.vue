<script setup lang="ts">
import { ref, watch } from 'vue'
import { ArrowLeft, ArrowRight, Clock, Close, Document, Link, Right, Reading, Shop } from '@element-plus/icons-vue'
import { people, shops, type Task } from './model'
import { recordLink } from './navigation'

const props = defineProps<{
  task: Task, origin: string, returnUrl: string, detailTitle?: string, outsideList: boolean,
  shared: boolean, recheck?: () => Promise<boolean>,
}>()
const dialog = ref<HTMLDialogElement>()
const selected = ref<number>()
const link = ref('')
const copied = ref(false)

watch(() => props.task.sources.length, count => {
  if (!count && dialog.value?.open) dialog.value.close()
})

async function view(index?: number) {
  if (props.recheck && !await props.recheck()) return
  if (!props.task.sources.length) return
  link.value = ''
  selected.value = index
  dialog.value?.showModal()
}

async function copyLink() {
  const url = new URL(location.pathname, location.origin)
  if (props.shared) url.search = '?demo=1'
  url.hash = recordLink(props.task)
  link.value = url.href
  copied.value = false
  try {
    await navigator.clipboard.writeText(link.value)
    copied.value = true
  } catch {
    dialog.value?.showModal()
  }
}
</script>

<template>
  <article :data-kind="task.kind" :aria-label="task.title">
    <div class="breadcrumb">
      <template v-if="detailTitle">
        <a :href="returnUrl"><ArrowLeft />返回{{ origin }}</a>
        <span class="record">
          <strong>{{ detailTitle }}</strong>
          <span v-if="outsideList">不在当前列表中</span>
        </span>
      </template>
      <template v-else><span>{{ origin }}</span><ArrowRight />{{ task.id }}</template>
      <button @click="copyLink"><Link />{{ copied ? '已复制链接' : '复制链接' }}</button>
    </div>
    <div class="title">
      <h2>{{ task.title }}</h2><b class="tag">{{ task.state }}</b>
    </div>
    <div class="byline">
      <span v-if="task.owner"><b class="avatar">{{ people[task.owner].name[0] }}</b>处理人 {{ people[task.owner].name }}</span>
      <span v-else>待认领</span>
      <span><Shop />{{ shops[task.shop] }}</span>
      <span><Clock />{{ shared ? '截止 ' + task.due : '今天 ' + task.due + ' 前' }}</span>
    </div>

    <section v-if="shared" class="summary">
      <p>{{ task.next }}</p>
      <button v-if="task.sources.length" @click="view()"><Reading />核对原文</button>
      <span v-else>暂无可用原文，请补充授权</span>
    </section>
    <section v-else-if="task.kind === '规格差异'" class="comparison">
      <figure>
        <img src="./desk-tray.png" alt="桌下理线架 B 款的夹持安装方式" />
        <figcaption>CABLE-01　/　B 款</figcaption>
      </figure>
      <div class="measure">
        <h3>桌下理线架 · 夹持厚度上限</h3>
        <div class="values">
          <div>B1 当前批<strong>35 <small>mm</small></strong></div><Right />
          <div>B2 新批<strong>32 <small>mm</small></strong></div>
        </div>
        <p>上限降低 3 mm，美国站尚未确认切换时间。</p>
      </div>
    </section>
    <section v-else class="excerpt">
      <h3>{{ task.sources[0]?.title }}</h3>
      <blockquote>{{ task.sources[0]?.text }}</blockquote>
      <p>CABLE-01　/　桌下理线架 B 款</p>
    </section>

    <slot />
    <section v-if="!shared" class="sources">
      <h3>核对依据 <small>{{ task.sources.length }} 份原文</small></h3>
      <button v-for="(source, index) in task.sources" :key="source.title" @click="view(index)">
        <Document /><strong>{{ source.title }}</strong><span>{{ source.excerpt }}</span><ArrowRight />
      </button>
    </section>
    <section v-if="!shared" class="next">
      <h3>下一步</h3>
      <p>{{ task.next }}</p>
    </section>
    <footer v-if="!shared">
      <span>仅供演示，未发布、未发送</span>
      <button class="primary" @click="view()"><Reading />对照原文</button>
    </footer>

    <dialog ref="dialog" :aria-label="link ? '记录链接' : '核对原文'" @click.self="dialog?.close()">
      <section>
        <div class="dialog-head">
          <h2>{{ link ? '记录链接' : '核对原文' }} · {{ task.id }}</h2>
          <button aria-label="关闭" @click="dialog?.close()"><Close /></button>
        </div>
        <div v-if="link" class="source-text">
          <label>请手动复制当前记录的链接<input :value="link" readonly @focus="($event.target as HTMLInputElement).select()" /></label>
        </div>
        <div v-else class="source-text">
          <p>合成演示资料 · {{ shops[task.shop] }} · CABLE-01</p>
          <section v-for="source in task.sources.filter((_, i) => selected == null || selected === i)" :key="source.title">
            <h3>{{ source.title }}</h3><blockquote>{{ source.text }}</blockquote>
          </section>
          <button v-if="selected != null" class="primary" @click="selected = undefined">对照全部原文</button>
        </div>
      </section>
    </dialog>
  </article>
</template>

<style scoped>
article { min-width: 0; padding: 24px clamp(22px, 2.5vw, 48px) 0; display: flex; flex-direction: column; overflow-y: auto; }
.breadcrumb, .title, .byline, .byline span, footer, .sources button, .values { display: flex; align-items: center; gap: 10px; }
.breadcrumb, .byline, .measure p, .excerpt p, .source-text > p, footer { color: var(--secondary); font-size: 13px; }
.breadcrumb { flex-wrap: wrap; }
.breadcrumb > svg { width: 12px; }
.record { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; padding-left: 12px; border-left: 1px solid var(--line); }
.record strong { color: #172c32; overflow-wrap: anywhere; }
.record span { background: #edf3f8; padding: 2px 8px; border-radius: 5px; font-size: 12px; }
.breadcrumb button { margin-left: auto; color: var(--brand); }
.title { margin: 22px 0 10px; flex-wrap: wrap; }
.title h2 { font-size: clamp(22px, 2vw, 28px); line-height: 1.35; }
.byline { flex-wrap: wrap; gap: 10px 22px; }
.byline span { gap: 6px; }
.byline svg { width: 16px; }
.byline .avatar { width: 23px; height: 23px; }
.summary { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 16px; background: #edf8f5; padding: 14px 16px; border-radius: 10px; margin-top: 18px; color: #164f49; }
.summary p { flex: 1 0 68%; }
.summary button { color: var(--brand); font-weight: 600; white-space: nowrap; }
.comparison, .excerpt { border: 1px solid var(--line); border-radius: 12px; margin: 24px 0; }
.comparison { display: grid; grid-template-columns: 42% 1fr; }
figure { margin: 0; position: relative; overflow: hidden; border-radius: 11px 0 0 11px; }
figure img { position: absolute; width: 100%; height: 100%; object-fit: cover; }
figcaption { position: absolute; inset: 12px auto auto 12px; color: white; background: #172421bd; padding: 3px 9px; font-size: 12px; border-radius: 5px; }
.measure { padding: 20px; }
.values { margin: 16px 0 12px; gap: 9%; font-size: 13px; color: var(--secondary); }
.values strong { color: #172c32; font-size: 32px; display: block; line-height: 1.3; }
.values div:last-child strong { color: var(--brand); }
.values svg { width: 24px; }
.values small { font-size: 16px; }
.sources h3 { margin-bottom: 12px; }
.sources small { color: var(--secondary); font-size: 13px; font-weight: 400; margin-left: 8px; }
.sources button { padding: 12px 14px; border: 1px solid var(--line); width: 100%; text-align: left; margin-top: 8px; border-radius: 8px; }
.sources button:hover { border-color: #84b8b0; background: #f3faf8; }
.sources button span { margin-left: auto; color: var(--secondary); font-size: 13px; }
.sources svg { color: var(--brand); }
.sources svg:last-child { width: 14px; }
.next { margin: 24px 0; padding: 16px 20px; border-radius: 10px; background: #edf8f5; color: #164f49; }
.next p { margin-top: 6px; line-height: 1.8; }
footer { margin-top: auto; padding: 16px 0 22px; justify-content: space-between; border-top: 1px solid var(--line); }
.excerpt, .source-text { padding: 20px; }
.excerpt { background: #f5f8fa; }
.source-text section { margin: 18px 0; }
blockquote { margin: 12px 0; font-size: 16px; line-height: 1.7; overflow-wrap: anywhere; }
.source-text blockquote { padding: 14px; border-left: 3px solid #66b3a5; background: #f2f8f7; }
.source-text input { width: 100%; padding: 10px; margin-top: 10px; }
@media (max-width: 1120px) {
  .comparison { grid-template-columns: 36% 1fr; }
  .measure { padding: 16px; }
  .values { gap: 6%; }
}
@media (max-width: 580px) {
  article { padding: 16px 16px 0; }
  .record { order: 1; width: 100%; padding: 0; border: 0; }
  .title { margin-top: 15px; }
  .byline { gap: 8px 12px; }
  .comparison { display: flex; flex-direction: column; }
  figure { height: 148px; border-radius: 11px 11px 0 0; }
  .values { gap: 12%; margin: 10px 0; }
  .values strong { font-size: 28px; }
  .sources button { padding: 10px; gap: 6px; font-size: 13px; }
  .sources button span { font-size: 12px; white-space: nowrap; }
  footer span { font-size: 12px; }
}
</style>
