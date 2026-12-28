<script setup lang="ts">
import { computed, onMounted, onUnmounted, provide, ref, watch } from 'vue'
import { ArrowDown, ArrowRight, Box, ChatLineRound, Close, Files, House, Lock,
  Monitor, Picture, Search, Setting, Shop as ShopIcon, Sort, Switch, Tickets, Document, EditPen } from '@element-plus/icons-vue'
import AnswerDesk from './features/advice/AnswerDesk.vue'
import type { Directory, Question, Result as Answer } from './features/advice/advice'
import ContentDesk from './features/content/ContentDesk.vue'
import DisplayDesk from './features/content/DisplayDesk.vue'
import { useMarket } from './features/collaboration/useMarket'
import ObservationPage from './features/content/ObservationPage.vue'
import { displayKey, type DisplayResource, type DisplayState, type Observation, type Target } from './features/content/display'
import CopyTrace from './features/content/CopyTrace.vue'
import { CopySession, openShop, type Change as CopyChange, type State as CopyState, type Checklist, type ShopDirectory } from './features/content/content'
import CaseDesk from './features/cases/CaseDesk.vue'
import UsCases from './features/cases/UsCases.vue'
import DemoLogin from './features/collaboration/DemoLogin.vue'
import TaskCollaboration from './features/collaboration/TaskCollaboration.vue'
import { useDesk, type Ticket } from './features/collaboration/useDesk'
import { ReviewHistory } from './features/facts/lookup'
import ReviewDesk from './features/facts/ReviewDesk.vue'
import type { ReviewState, Change, Lookup, Result } from './features/facts/review'
import FactReview from './features/facts/FactReview.vue'
import type { Ledger, Submission } from './features/facts/imports'
import HealthPage from './features/health/HealthPage.vue'
import AccessSettingsPanel from './features/settings/AccessSettingsPanel.vue'
import AiRuntimePanel from './features/settings/AiRuntimePanel.vue'
import ConnectorPanel from './features/settings/ConnectorPanel.vue'
import TaskDetail from './features/desk/TaskDetail.vue'
import { pages, people, searchTasks, shops, type Actor, type Market } from './features/desk/model'
import { createPreviewScope, previewShops, visibleTasks } from './features/desk/preview'
import { listLink, readRoute, recordLink } from './features/desk/navigation'
import './workbench.css'

const icons = { inbox: Files, goods: Box, cases: ChatLineRound, settings: Setting }
const kinds = { 规格差异: Switch, 客户来信: ChatLineRound, 图片纠正: Picture, 多语文案: Tickets }

const { enabled: shared, desk, busy, checking, notice, signIn, signOut, reload, submit, resource, observation, downloadFile, caseResource, caseFile } =
  useDesk<Target>()
const previewScope = createPreviewScope()
if (!shared) previewScope.read('open', history.state?.previewChoice)
const { actor, reselect } = previewScope
const reselectHint = '无法确认当前预览范围。请在右上角重新选择演示身份，再确认店铺。'
const member = computed(() => desk.value?.actor ?? actor.value)
const merchant = computed(() => desk.value?.merchant ?? '海岬家居')
const localDemo = !shared && ['127.0.0.1', 'localhost', '[::1]'].includes(location.hostname)
const { granted, market, changeMarket, showUs, showJapan } =
  useMarket(desk, shared, previewScope.market, () => previewShops[actor.value])
const shopNames = computed(() => granted.value.map(s => shops[s]).join('、'))
const profile = computed(() => people[member.value])
const markets = computed<Market[]>(() => {
  const allowed = granted.value
  return allowed.length > 1 ? ['all', ...allowed] : [...allowed]
})
const route = ref(readRoute(location.hash))
const page = computed(() => route.value.page)
const heading = computed(() => page.value === 'health' ? '服务状态' : pages[page.value])
const visible = computed(() => shared
  ? desk.value?.tasks.filter(t => market.value === 'all' || t.shop === market.value) ?? []
  : visibleTasks(actor.value, market.value))
const scoped = computed(() => visible.value.filter(t => page.value === 'inbox' || page.value === t.workspace))
const mine = computed(() => scoped.value.filter(t => t.owner === member.value))
const reverse = ref(false)
const queue = computed(() => {
  const items = route.value.mine ? mine.value : scoped.value
  return reverse.value ? items.slice().reverse() : items
})
const casePanel = computed(() => shared && route.value.target?.workspace === 'cases' && route.value.panel === 'contacts')
const jpProduct = computed(() => market.value === 'jp' && desk.value?.productMappings?.includes('L-JP')
  ? desk.value.tasks.find(t => t.workspace === 'goods' && t.canReadMaterials) : undefined)
const jpCopyLink = computed(() => jpProduct.value && recordLink(jpProduct.value, route.value) + '&panel=content&mapping=L-JP')
// Keep the home filter separate from the listing being checked. The link records
// the return path; both mappings must still be visible on the current desk.
const usReviewFromJp = computed(() => {
  const { viaJpCopy, panel, mapping, history, owned } = route.value
  return jpProduct.value && viaJpCopy && panel === 'review' && mapping === 'L-US' &&
    (history || owned) && desk.value?.productMappings?.includes('L-US')
})
const current = computed(() => {
  const { target, mapping, panel } = route.value
  if (target?.workspace === 'goods' && target.id === jpProduct.value?.id) {
    if (usReviewFromJp.value || (mapping === 'L-JP' && (panel === 'content' || panel === 'review'))) return jpProduct.value
  }
  if (target) return visible.value.find(t => t.workspace === target.workspace && t.id === target.id)
  return queue.value[0]
})
const detailTitle = computed(() => {
  const task = route.value.target && current.value
  return task ? `${pages[task.workspace]} · ${task.id}` : undefined
})
// Chromium restores history titles independently of the DOM. Keep record IDs in the visible detail only.
const cached = ref(false)
const tabModule = computed(() => {
  if (cached.value) return undefined
  if (!route.value.target || casePanel.value) return heading.value
  return current.value ? pages[current.value.workspace] : undefined
})
const ticket = computed(() => desk.value?.tasks.find(t => t === current.value))
const product = computed(() => ticket.value?.workspace === 'goods' ? ticket.value : undefined)
const viewerKey = computed(() => JSON.stringify([desk.value?.merchant, member.value, product.value?.id, !!route.value.target]))
const assignmentKey = computed(() => JSON.stringify([viewerKey.value, product.value?.owner, product.value?.revision]))
const productRoute = computed(() => [product.value?.canReadMaterials, route.value.mapping,
  route.value.place, route.value.ticket, route.value.observation, route.value.history, route.value.owned].join('-'))
const productKey = computed(() => assignmentKey.value + productRoute.value)
// Remount on navigation, even between two entries for the same URL. ReviewHistory
// owns the inputs for each entry. A desk refresh alone keeps the current visit.
const reviewVisit = ref(0)
const reviewKey = computed(() => viewerKey.value + '/' + reviewVisit.value)
const materials = computed(() => product.value?.canReadMaterials ? product.value : undefined)
const reviewHistory = new ReviewHistory()
watch([viewerKey, () => !!materials.value], () => reviewHistory.clear())
const shopsInTask = ref(new CopySession())
watch([viewerKey, assignmentKey], ([viewer], [previous]) => {
  // A new assignment starts without drafts or grants. Only the same viewer on the
  // same item can request their preferred shop again, subject to the live directory.
  const next = new CopySession()
  if (viewer === previous) next.mapping = shopsInTask.value.mapping
  shopsInTask.value = next
})
watch(product, task => {
  // A material grant can change while the same reviewer still has both copy shops.
  if (task) shopsInTask.value.limitEdits(task.canReadMaterials && task.owner === desk.value?.actor
    ? task.editableShops ?? [] : [])
})
// The focused display page can outlive a listing grant. A desk refresh may remove
// that listing before a display request is even allowed to start.
watch(() => desk.value?.productMappings, mappings => {
  if (!mappings) return
  // Without material access the desk cannot report which shops still allow copy review.
  // Drop edits now and let the next copy directory validate the shop preference.
  if (product.value?.canReadMaterials === false) shopsInTask.value.discard(undefined, 'materials')
  else shopsInTask.value.limitTo(mappings)
}, { flush: 'sync' })
const reviewLink = computed(() => {
  const task = materials.value
  if (!task) return
  const source = task === jpProduct.value && route.value.panel === 'content' ? '&via=jp-copy' : ''
  return recordLink(task, route.value) + '&panel=review' + source
})
const productReturn = computed(() => product.value && product.value !== jpProduct.value
  ? recordLink(product.value, route.value) : listLink(page.value, route.value.mine))
const importsLink = computed(() => materials.value && recordLink(materials.value, route.value) + '&panel=imports')

const imageLink = computed(() => materials.value && market.value !== 'jp' && desk.value?.productMappings?.includes('L-US')
  ? recordLink(materials.value, route.value) + '&panel=display&mapping=L-US' : undefined)
const caseLink = computed(() => showUs.value && route.value.ticket
  ? '#/cases/us/' + encodeURIComponent(route.value.ticket) + '?panel=contacts&from=' + page.value : undefined)

// Capture the assignment at dispatch. A panel can disappear while its write settles.
// Never use that response to modify a new assignment, even if the same task is reopened.
async function shopPage<T extends ShopDirectory & { assignmentRevision?: number }>(task: Ticket,
    name: 'copies' | 'review' | 'decisions' | 'supply' | 'display' | 'cutover' | 'questions',
    mapping?: string, change?: object, settleSave?: (page: T | null) => void) {
  const shops = shopsInTask.value
  let denied = false
  let mismatch = false
  const page = await resource<T>(task, name, change, change ? undefined : mapping, {
    accept: result => {
      // Shop switches can bypass the desk, and handoff can occur between two reads.
      // A different assignment must not update this session's grants, drafts or pending save.
      if (name === 'copies' && result.assignmentRevision !== task.revision) {
        mismatch = true
        return
      }
      shops.observe(result)
      settleSave?.(result)
    },
    denied: () => {
      if (change) return settleSave?.(null)
      // The questions directory requires material access. On denial, keep
      // the shop preference for a fresh copy directory to check.
      shops.discard(mapping, name === 'copies' ? 'directory' : 'materials')
      denied = true
    },
  })
  if (shops !== shopsInTask.value || task !== product.value) return
  if (mismatch) {
    // Rebuild from the authoritative ticket only when it has advanced. Never replay a write.
    if (page?.assignmentRevision && page.assignmentRevision > task.revision && !checking.value) await reload()
    return
  }
  return denied ? null : page
}

const loadDisplay: DisplayResource = async (task, mapping, change) => {
  const current = materials.value
  if (current && current === task) return await shopPage<DisplayState>(current, 'display', mapping, change) ?? undefined
}
provide(displayKey, loadDisplay)

async function review(mapping?: string, change?: Change) {
  const task = materials.value
  if (!task) return
  const view = route.value
  if (!change) return openShop(shop => shopPage<ReviewState>(task, 'review', shop),
    mapping, () => task === materials.value && view === route.value)
  return await shopPage<ReviewState>(task, 'action' in change ? 'decisions' : 'supply', mapping, change) ?? undefined
}

async function resolve(input: Lookup) {
  if (product.value) return resource<Result>(product.value, 'resolve', input)
}

async function loadImports(body?: Submission) {
  if (product.value) return resource<Ledger>(product.value, 'imports', body)
}

async function loadCopies(mapping?: string, change?: CopyChange) {
  if (!product.value) return
  return shopPage<CopyState>(product.value, 'copies', mapping, change, shopsInTask.value.saving(change))
}

async function loadChecklist() {
  if (materials.value) return await shopPage<Checklist>(materials.value, 'cutover') ?? undefined
}

async function loadObservation(mapping: string, reference: string) {
  const task = materials.value
  if (!task) return
  const session = shopsInTask.value
  const view = route.value
  // A single observation says nothing about other shops. Reconcile the live directory
  // only for an editor carrying drafts. A reader follows just the original citation.
  if (session.edits.size && !await directory()) return
  if (task !== materials.value || view !== route.value) return
  const record = await observation<Observation>(task, mapping, reference)
  // The grant may have changed between reads. A rejected reference alone cannot revoke it.
  if (record === null && session.edits.has(mapping) && task === materials.value && view === route.value) {
    await directory()
  }
  return record ?? undefined
}

async function download(mapping: string, id: string, name: string) {
  if (!product.value) return false
  return downloadFile(product.value, mapping, id, name)
}

async function directory() {
  if (!product.value) return
  return await shopPage<Directory>(product.value, 'questions') ?? undefined
}

async function ask(question: Question) {
  if (product.value) return resource<Answer>(product.value, 'questions', question)
}

const query = ref('')
const search = ref<HTMLDialogElement>()
const matches = computed(() => searchTasks(visible.value, query.value))

let activeHash = location.hash
function refresh() {
  activeHash = location.hash
  if (search.value?.open) search.value.close()
  route.value = readRoute(location.hash)
  if (route.value.panel === 'review') reviewVisit.value++
  if (!shared && !history.state?.previewChoice) previewScope.remember()
  if (desk.value) void reload()
}

async function openSearch() {
  query.value = ''
  if (!shared || (await reload() && desk.value?.tasks.length)) search.value?.showModal()
}

function keyboard(event: KeyboardEvent) {
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k' &&
      search.value && !document.querySelector('dialog[open]')) {
    event.preventDefault()
    openSearch()
  }
}

watch(desk, (value, previous) => {
  if (!value || previous?.tasks.some(old => !value.tasks.some(t => t.id === old.id))) {
    if (search.value?.open) search.value.close()
    query.value = ''
    reverse.value = false
  }
})
function publishTitle() {
  const next = tabModule.value ? tabModule.value + ' · AI 运营工作台' : 'AI 运营工作台'
  // Consecutive entries can share a DOM title but have different cached tab titles.
  // Chromium ignores an identical assignment, so publish a change within this turn.
  if (document.title === next) document.title = '工作台'
  document.title = next
}
watch([route, tabModule], publishTitle, { immediate: true })

function changeScope(source: 'actor' | 'market', event: Event) {
  const value = (event.target as HTMLSelectElement).value
  if (shared) changeMarket(value as Market)
  else if (source === 'actor') previewScope.save(value as Actor, 'all')
  else previewScope.save(actor.value, value as Market)
  // Never carry an open source or search across a demo scope change.
  if (search.value?.open) search.value.close()
  query.value = ''
  const path = listLink(page.value, source === 'market' && route.value.mine)
  if (shared) {
    history.replaceState(null, '', path)
    void reload()
  } else previewScope.remember(path)
  activeHash = location.hash
  route.value = readRoute(path)
}

// Do not freeze preview content that may be out of scope when this document returns.
function hidePreview(event: PageTransitionEvent) {
  previewScope.suspend()
  if (event.persisted) cached.value = true
}

function traverse() {
  if (cached.value) return
  if (!shared) {
    previewScope.remember()
    query.value = ''
  }
  // A changed hash will run refresh once via hashchange. For the same URL
  // only popstate fires, and the destination review may have different inputs.
  if (activeHash !== location.hash) return
  if (shared && route.value.panel === 'review') refresh()
  else publishTitle()
}

function restorePreview(event: PageTransitionEvent) {
  if (!event.persisted) return
  previewScope.read('restore')
  previewScope.remember()
  query.value = ''
  activeHash = location.hash
  route.value = readRoute(location.hash)
  cached.value = false
}

onMounted(() => {
  if (!shared) {
    previewScope.remember()
    window.addEventListener('pagehide', hidePreview)
    window.addEventListener('pageshow', restorePreview)
  }
  window.addEventListener('popstate', traverse)
  window.addEventListener('hashchange', refresh)
  window.addEventListener('keydown', keyboard)
})
onUnmounted(() => {
  window.removeEventListener('popstate', traverse)
  window.removeEventListener('pagehide', hidePreview)
  window.removeEventListener('pageshow', restorePreview)
  window.removeEventListener('hashchange', refresh)
  window.removeEventListener('keydown', keyboard)
})
</script>

<template>
  <DemoLogin v-if="shared && !desk" :busy="busy" :notice="notice" @enter="signIn" />
  <HealthPage v-else-if="page === 'health'" />
  <div v-else-if="!cached" class="workbench" :class="{ shared }">
    <header class="topbar">
      <a href="#/inbox" class="logo"><img src="./mark.svg?no-inline" alt="" width="32" height="32" />AI 运营工作台</a>
      <div class="context">
        <span class="merchant"><ShopIcon />{{ merchant }}<ArrowRight /></span>
        <span v-if="casePanel">问题处理 · 客服待办</span>
        <span v-else-if="product && route.panel">商品事项 · {{ product.id }}</span>
        <label v-else-if="markets.length" class="choice">
          {{ shops[market] }}<ArrowDown v-if="markets.length > 1" />
          <select :value="market" autocomplete="off" aria-label="店铺范围" :disabled="markets.length === 1 || (shared && busy)"
                  @change="changeScope('market', $event)">
            <option v-for="shop in markets" :key="shop" :value="shop">{{ shops[shop] }}</option>
          </select>
        </label>
        <span v-else>无店铺权限</span>
      </div>
      <a v-if="localDemo" class="demo-label" href="?demo=1#/inbox" title="需启用本机协作演示并重新核对授权">进入协作演示<ArrowRight /></a>
      <span v-else class="demo-label">{{ desk ? '协作演示' : '演示数据' }}</span>
      <button class="search-trigger" :disabled="shared && !visible.length" aria-label="搜索工作台" @click="openSearch">
        <Search /><span>搜索任务、SKU 或编号</span><kbd>Ctrl K</kbd>
      </button>
      <div v-if="desk" class="identity choice">
        <b class="avatar">{{ profile.name[0] }}</b>{{ profile.name }}
        <button :disabled="busy" @click="reload">刷新</button>
        <button @click="signOut()">退出</button>
      </div>
      <label v-else class="choice identity">
        <b class="avatar">{{ profile.name[0] }}</b><span>{{ profile.name }} · </span>{{ profile.role }}<ArrowDown />
        <select :value="actor" autocomplete="off" @change="changeScope('actor', $event)" aria-label="切换演示身份">
          <option v-for="(person, key) in people" :key="key" :value="key">{{ person.name }} · {{ person.role }}</option>
        </select>
      </label>
    </header>

    <nav aria-label="工作空间">
      <div class="nav-label">工作空间</div>
      <a v-for="(label, key) in pages" :key="key" :href="listLink(key)"
         :aria-current="key === page ? 'page' : undefined">
        <component :is="icons[key]" />{{ label }}
        <span v-if="key === 'inbox' && visible.length" class="counter">{{ visible.length }}</span>
      </a>
      <a class="health-link" href="#/health"><Monitor />服务状态</a>
    </nav>

    <div v-if="desk && notice" role="alert" class="notice">
      {{ notice }}<button aria-label="关闭提示" @click="notice = ''"><Close /></button>
    </div>

    <main v-if="page === 'settings' && !route.target" class="settings">
      <h1>管理设置</h1>
      <p v-if="reselect" role="status">{{ reselectHint }}</p>
      <section>
        <h2><House />{{ merchant }}</h2>
        <dl>
          <dt>当前身份</dt><dd>{{ profile.name }} · {{ profile.role }}</dd>
          <dt>可见店铺</dt><dd>{{ shopNames || '未授权' }}</dd>
          <dt>资料来源</dt><dd>{{ desk ? '本机演示库，共享记录' : '合成演示资料，仅供内部预览' }}</dd>
          <dt>真实身份源</dt><dd>未接入</dd>
          <dt>AI 模型及店铺渠道</dt><dd>未接入</dd>
        </dl>
        <a v-if="showJapan" class="imports-link" href="#/cases/japan?panel=contacts&from=cases">客服岗位与待办<ArrowRight /></a>
        <p v-if="desk">固定响应仅用于流程演示。请在事项详情选择本次运行方式。草稿仅内部保存。</p>
        <p v-else>演示身份只影响本页样例。正式店铺权限由服务端核验。</p>
        <a class="primary" href="#/health"><Monitor />检查服务状态</a>
      </section>
      <AccessSettingsPanel />
      <AiRuntimePanel />
      <ConnectorPanel />
    </main>

    <UsCases v-else-if="desk && casePanel && showUs && route.target?.id.split('/')[0] === 'us'" :session="desk"
             :target="route.target.id" :busy="busy" :origin="page" :load="caseResource" />
    <CaseDesk v-else-if="desk && casePanel && showJapan && route.target && route.target.id.split('/')[0] !== 'us'" :session="desk" :busy="busy"
              :target="route.target.id" :origin="page" :load="caseResource" :download="caseFile" />

    <main v-else-if="!markets.length" class="empty">
      <Lock /><h1>当前身份没有业务权限</h1>
      <p v-if="reselect" role="status">{{ reselectHint }}</p>
      <p v-else>{{ desk ? '请联系管理员补充授权。' : '请联系管理员授权，或切换演示身份。' }}</p>
      <a href="#/settings">查看管理设置</a>
    </main>

    <main v-else-if="product && checking && (route.panel === 'content' || route.panel === 'observation' || route.panel === 'display')" class="empty">
      <p role="status">正在重新核对商品权限…</p>
    </main>

    <main v-else-if="desk && route.panel === 'display'" class="content-desk">
      <div class="bounds">
        <header class="group">
          <a v-if="caseLink" :href="caseLink">返回原工单</a>
          <a :href="product ? recordLink(product, route) : listLink(page)">返回原事项</a>
          <a v-if="reviewLink" :href="reviewLink + '&mapping=L-US&history=1'">审定与供货</a>
        </header>
        <DisplayDesk v-if="materials && imageLink && route.mapping === 'L-US'" :key="productKey"
                     :task="materials" :editable="materials.owner === desk.actor" :busy="busy" :load="loadDisplay"
                     initial="L-US" focused :focus-id="route.place" :suggestion="desk.imageTarget"
                     :observation-url="recordLink(materials) + '?panel=observation'" />
        <p v-else role="alert">当前范围无法打开这条记录</p>
      </div>
    </main>

    <ObservationPage :case-url="caseLink" v-else-if="desk && product && route.panel === 'observation'" :key="productKey"
                     :task="product" :mapping="route.mapping" :reference="route.observation" :busy="busy"
                     :return-url="productReturn" :load="loadObservation" />

    <ContentDesk v-else-if="desk && product && route.panel === 'content'"
                 :key="productKey" :task="product" :editable="product.canReadMaterials && product.owner === desk.actor" :busy="busy"
                 :return-url="productReturn" :review-url="reviewLink"
                 :initial-mapping="route.mapping" :image-url="imageLink"
                 :load="loadCopies" :download="download" :checklist="loadChecklist" :session="shopsInTask"
                 :observation-url="recordLink(product) + '?panel=observation'" @recheck="reload" />

    <AnswerDesk v-else-if="desk && product && reviewLink && route.panel === 'advice'"
                :key="productKey" :task="product" :busy="busy" :return-url="productReturn"
                :review-url="reviewLink" :load="directory" :ask="ask" />

    <ReviewDesk v-else-if="desk && product && importsLink && route.panel === 'review'" :key="reviewKey" :entries="reviewHistory"
                :checking="checking" :excluded="shopsInTask.excluded"
                :task="product" :editable="product.owner === desk.actor" :busy="busy" :load="review" :lookup="resolve"
                :initial-mapping="route.mapping" :show-history="route.history" :owned="route.owned"
                :return-url="usReviewFromJp && jpCopyLink ? jpCopyLink : productReturn" :imports-url="importsLink">
      <template #trace="{ decision }">
        <CopyTrace :decision="decision" :load="loadCopies" :busy="busy" />
      </template>
    </ReviewDesk>

    <FactReview v-else-if="desk && product && reviewLink && route.panel === 'imports'" :key="productKey"
                :task="product" :editable="product.owner === desk.actor" :busy="busy"
                :return-url="productReturn" :load="loadImports" :review-url="reviewLink" />

    <main v-else class="workspace" :class="{ opened: route.target, standalone: page === 'settings' }">
      <section v-if="page !== 'settings'" class="queue" aria-label="事项列表">
        <div class="queue-head">
          <h1>{{ heading }}</h1>
          <button :aria-label="reverse ? '按截止时间从早到晚' : '按截止时间从晚到早'" :title="reverse ? '截止晚的在前' : '截止早的在前'" @click="reverse = !reverse"><Sort /></button>
        </div>
        <div class="filters">
          <a :href="listLink(page)" :aria-current="!route.mine">全部 {{ scoped.length }}</a>
          <a :href="listLink(page, true)" :aria-current="route.mine">我负责 {{ mine.length }}</a>
        </div>
        <a v-if="page === 'goods' && importsLink" class="imports-link" :href="importsLink">
          <Document />导入与核对<ArrowRight />
        </a>
        <a v-if="jpCopyLink && (page === 'inbox' || page === 'goods')" class="imports-link"
           :href="jpCopyLink">日店商品文案<ArrowRight /></a>
        <a v-if="showUs && (page === 'inbox' || page === 'cases')" class="imports-link"
           :href="'#/cases/us?panel=contacts&from=' + page">
          <Tickets />美店投诉工单<ArrowRight />
        </a>
        <p v-if="showUs && desk?.usTotals?.total && (page === 'inbox' || page === 'cases')" class="us-totals">
          沟通结束 {{ desk.usTotals.ended }}/{{ desk.usTotals.total }} · 已结案 {{ desk.usTotals.closed }}/{{ desk.usTotals.total }}
          <span v-if="desk.usTotals.reopened"> · 重开 {{ desk.usTotals.reopened }}</span>
        </p>
        <a v-if="showJapan && (page === 'inbox' || page === 'cases')" class="imports-link"
           :href="'#/cases/japan?panel=contacts&from=' + page">
          <ChatLineRound />日店客服待办<ArrowRight />
        </a>
        <div class="items">
          <a v-for="task in queue" :key="task.id" class="task" :href="recordLink(task, route)"
             :aria-current="task === current" :data-kind="task.kind">
            <span class="task-icon"><component :is="kinds[task.kind]" /></span>
            <span class="brief">
              <strong>{{ task.title }}</strong>
              <span>{{ task.summary }}</span>
              <span class="meta">
                <b class="tag">{{ task.owner ? task.state : '待认领' }}</b>{{ shops[task.shop] }}
                <span v-if="shared && task.owner">{{ people[task.owner].name }}</span>
                <time>{{ task.due }}</time>
              </span>
            </span>
          </a>
          <div v-if="!queue.length" class="empty">
            <Files /><h2>{{ !scoped.length && desk ? '当前范围没有共享事项' : '暂无匹配事项' }}</h2>
            <p v-if="!scoped.length && desk && (page === 'inbox' || page === 'cases') && (showUs || showJapan)">请从上方店铺入口查看工单。</p>
            <a v-else-if="route.mine" :href="listLink(page)">查看全部</a>
            <p v-else>请检查店铺范围。</p>
          </div>
        </div>
      </section>
      <TaskDetail v-if="current" :key="[member, market, current.id, ticket?.evidenceRevision].join('-')" :task="current"
                  :shared="shared" :recheck="shared ? reload : undefined"
                  :return-url="listLink(page, route.mine)" :origin="heading" :detail-title="detailTitle"
                  :outside-list="page !== 'settings' && !queue.includes(current)">
        <div v-if="product" class="product-links" aria-label="商品操作">
          <a v-if="importsLink" :href="importsLink"><Document />商品资料核对<ArrowRight /></a>
          <a v-if="reviewLink" :href="reviewLink"><Tickets />审定与供货<ArrowRight /></a>
          <a :href="recordLink(product, route) + '&panel=content'"><EditPen />多语言稿件<ArrowRight /></a>
          <a v-if="imageLink" :href="imageLink"><Picture />核对美店图二<ArrowRight /></a>
          <a v-if="product.canReadMaterials" :href="recordLink(product, route) + '&panel=advice'"><ChatLineRound />员工试问<ArrowRight /></a>
        </div>
        <TaskCollaboration v-if="ticket && desk" :ticket="ticket" :actor="desk.actor" :busy="busy"
                       @submit="submit(ticket, $event)" />
      </TaskDetail>
      <div v-else-if="route.target" class="empty">
        <Lock /><h2>当前范围无法打开这条记录</h2>
        <p>请检查链接、店铺或身份权限。</p>
        <a :href="listLink(page, route.mine)">返回{{ heading }}</a>
      </div>
    </main>

    <dialog v-if="!shared || visible.length" ref="search" aria-label="搜索工作台" @click.self="search?.close()">
      <section>
        <div class="dialog-head">
          <Search />
          <input v-model="query" autocomplete="off" aria-label="搜索任务、SKU 或编号"
                 placeholder="输入任务、SKU 或编号" autofocus />
          <button aria-label="关闭搜索" @click="search?.close()"><Close /></button>
        </div>
        <div class="results">
          <a v-for="t in matches" :key="t.id" :href="recordLink(t, route)" @click="search?.close()">
            <span><strong>{{ t.title }}</strong><small>{{ t.id }} · {{ shops[t.shop] }} · {{ t.state }}</small></span>
            <ArrowRight />
          </a>
          <p v-if="!matches.length" class="empty">当前范围没有匹配记录</p>
        </div>
      </section>
    </dialog>
  </div>
</template>
