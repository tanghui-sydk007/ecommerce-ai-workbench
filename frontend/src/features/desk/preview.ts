import { computed, shallowRef } from 'vue'
import { people, shops, type Actor, type Market, type Shop, type Task } from './model'

// Local preview only. Collaborative tasks and scope come from the server.
export const previewShops: Record<Actor, readonly Shop[]> = {
  op: ['us', 'jp'],
  cs: ['us'],
  qa: ['us', 'jp'],
  admin: [],
  guest: [],
}

const scopeKey = 'demo.scope'
const checkKey = 'demo.scope.check'
const reselectMarker = '??'
const actorKey = 'demo.actor'
const marketKey = 'demo.market'
type Scope = [Actor, Market]
const denied: Scope = ['guest', 'all']

// Even a single old preference (demo.actor=op) has room for two UTF-16 units.
// Keep the choice codes stable (append only) for compact and full records.
const firstCode = 0xe000
const choices: Scope[] = [
  ['op', 'all'], ['op', 'us'], ['op', 'jp'], ['cs', 'us'],
  ['qa', 'all'], ['qa', 'us'], ['qa', 'jp'], ['admin', 'all'], ['guest', 'all'],
]

function selection(actor: string | null, market: string | null): Scope {
  const role = actor ?? 'op'
  const shop = market ?? 'all'
  if (!Object.hasOwn(people, role) || !Object.hasOwn(shops, shop)) return denied
  const allowed = previewShops[role as Actor]
  return [role as Actor, allowed.length < 2 ? allowed[0] ?? 'all' : shop as Market]
}

type Legacy = { actor: boolean, market: boolean, reserved: boolean }
type RecordState = { stamp: string, legacy?: Legacy }
type Baseline = RecordState & { fields: string, checked?: string }
type RecordValue = RecordState & { key: string, scope: Scope, compact: boolean }
type Snapshot = RecordValue & Baseline & { conflict: boolean, blocked: boolean }
// Only an invalidation notice is shared through same-tab navigation entries.
// Neither a history entry nor its ordering can grant access to a shop.
type Change = { sequence: number } & (
  | { result: 'observed', legacy?: Legacy }
  | { result: 'saved' | 'localShop' | 'unconfirmed' }
)
type PageState = {
  against?: Baseline, change?: Change, pending?: Scope, uncertain?: boolean
}

const width = 33 // choice plus a fresh id, even after the previous key was deleted
function reserveSlot(marker: string) {
  for (const size of [width, 2]) {
    try {
      const blank = marker.padEnd(size)
      sessionStorage.setItem(scopeKey, blank)
      return blank
    } catch { /* A full tab may only have room for the compact format. */ }
  }
  return null
}

function readRecord(reserve: boolean, actor: string | null, market: string | null): RecordValue {
  let entry = sessionStorage.getItem(scopeKey)
  // If a full tab had only a legacy preference, it was replaced in place.
  for (const [key, value] of [[scopeKey, entry], [actorKey, actor], [marketKey, market]] as const) {
    if (value === reselectMarker) return { key, stamp: value, scope: denied, compact: true }
    if (!value || (value.length !== 2 && (value.length !== width || !/^!?[0-9a-f]+$/.test(value.slice(1))))) continue
    const scope = choices[value.charCodeAt(0) - firstCode]
    if (scope) return { key, stamp: value, scope, compact: value.length === 2 }
  }
  if (entry?.trim()) {
    const [role, shop, ...extra] = entry.trimEnd().split(':')
    const scope = role && shop && !extra.length ? selection(role, shop) : denied
    return { key: scopeKey, stamp: entry, scope, compact: true }
  }
  // Keep the reservation whitespace-compatible with older previews. The
  // first two positions only record which legacy fields have been observed.
  // A new document without a navigation log can still detect a lost field.
  const marker = (actor === null ? ' ' : '\t') + (market === null ? ' ' : '\t')
  const missing = (entry?.[0] === '\t' && actor === null) || (entry?.[1] === '\t' && market === null)
  if (entry === null && reserve) entry = reserveSlot(marker)
  else if (entry && !missing && !entry.startsWith(marker)) {
    try { sessionStorage.setItem(scopeKey, marker.padEnd(entry.length)) }
    catch { /* A read-only tab can still use the observed fields. */ }
  }
  // Never delete an old preference before a write that may itself fail.
  let key = scopeKey
  if (entry === null) {
    if (actor && actor.length >= 2) key = actorKey
    else if (market && market.length >= 2) key = marketKey
  }
  return {
    key, stamp: JSON.stringify([actor, market]), scope: missing ? denied : selection(actor, market),
    compact: key !== scopeKey || entry?.length === 2,
    legacy: { actor: actor !== null, market: market !== null, reserved: entry !== null },
  }
}

// The legacy preview only writes demo.actor and demo.market. Keep a witness
// of those fields alongside the saved choice. Losing the witness or seeing
// a conflicting legacy edit invalidates the choice, never grants another.
function nonce() {
  const id = crypto.getRandomValues(new Uint32Array(4))
  return Array.from(id, n => n.toString(16).padStart(8, '0')).join('')
}

function confirm(fields: string, token = nonce()) {
  try {
    sessionStorage.setItem(checkKey, token + fields)
    if (sessionStorage.getItem(checkKey) === token + fields) return token
  } catch { /* A full tab may only fit the choice, without its witness. */ }
}

function snapshot(reserve: boolean): Snapshot {
  const actor = sessionStorage.getItem(actorKey)
  const market = sessionStorage.getItem(marketKey)
  const witness = sessionStorage.getItem(checkKey)
  // Reserving again would hide a missing primary record from a new page.
  const record = readRecord(reserve && (!witness || witness === reselectMarker), actor, market)
  const fields = JSON.stringify([record.key === actorKey ? null : actor, record.key === marketKey ? null : market])
  const required = record.stamp.length === width && record.stamp[1] === '!'
  let checked = witness && /^[0-9a-f]{32}\[/.test(witness) ? witness.slice(0, 32) : undefined
  const blocked = witness === reselectMarker || record.stamp === reselectMarker
  // Older two-unit records do not embed a witness. An edit to either
  // legacy field still conflicts with them, even in a fresh document.
  const mismatch = (record.key !== actorKey && actor !== null && actor !== record.scope[0]) ||
    (record.key !== marketKey && market !== null && market !== record.scope[1])
  const changedFields = !record.legacy && (checked ? witness?.slice(32) !== fields : mismatch)
  const missing = !!checked && !!record.legacy && !record.legacy.reserved
  const conflict = missing || changedFields || (required && (!checked || checked.slice(1) !== record.stamp.slice(2)))
  if (!blocked && !conflict && !checked && reserve) checked = confirm(fields)
  return { ...record, fields, checked, conflict, blocked }
}

function baseline({ stamp, legacy, fields, checked }: Baseline): Baseline {
  return { stamp, legacy, fields, checked }
}

function lostPreference(before?: Legacy, after?: Legacy) {
  if (!after) return false
  return !before || (before.reserved && !after.reserved) ||
    (before.actor && !after.actor) || (before.market && !after.market)
}

function latestChange(current?: Change) {
  // A frozen document misses events. Re-read the tab's entries on restoration,
  // including forward entries, without relying on URL differences or the clock.
  for (const entry of window.navigation?.entries() ?? []) {
    const change: Change | undefined = entry.getState()?.previewChange
    if (change && change.sequence > (current?.sequence ?? 0)) current = change
  }
  return current
}

function hasHistoryGap() {
  // Chromium may include the initial blank page in history.length. A larger
  // gap can hide a same-origin document beyond a different origin.
  return !!window.navigation && history.length > window.navigation.entries().length + 1
}

// A reselect prompt belongs to this tab, not just the document that caught
// the conflict. Never store an identity here or grant access on a notification.
function requireChoice() {
  try {
    sessionStorage.setItem(checkKey, reselectMarker)
  } catch {
    try {
      // With only a compact slot left, invalidate it in place. If all
      // writes fail, losing the witness still revokes a guarded choice.
      const witness = sessionStorage.getItem(checkKey)
      if (witness === reselectMarker) return
      if (witness) sessionStorage.removeItem(checkKey)
      else {
        const record = readRecord(false, sessionStorage.getItem(actorKey), sessionStorage.getItem(marketKey))
        sessionStorage.setItem(record.key, reselectMarker)
      }
    } catch { /* Retry on departure. The navigation notice remains. */ }
  }
}

function hasTabLog() {
  const nav = window.navigation
  if (!nav?.currentEntry || hasHistoryGap()) return false
  const root = new URL('.', location.href).href
  return nav.entries().every(entry => {
    if (entry.sameDocument || !entry.url || entry.getState()?.previewChange) return true
    const address = new URL(entry.url)
    const path = address.origin + address.pathname
    return path !== root && path !== root + 'index.html'
  })
}

function encode(scope: Scope, saved: Snapshot, sequence: number, checked?: string) {
  const index = choices.findIndex(([role, shop]) => role === scope[0] && shop === scope[1])
  if (index < 0) throw new Error('Unknown preview choice')
  const code = String.fromCharCode(firstCode + index)
  if (saved.compact) {
    // Without room for a full id, the tab change notice also distinguishes
    // successive writes of the same value, including after deletion.
    const revision = saved.stamp.length === 2 ? saved.stamp.charCodeAt(1) + 1 : sequence
    return code + String.fromCharCode(revision % 0xd800)
  }
  return code + (checked ? '!' + checked.slice(1) : nonce())
}

// Check the saved record before considering a page-local selection. Navigation
// entries carry presence and invalidation only, never a role or a shop to grant.
type Activation = 'open' | 'reload' | 'restore' | 'unverified'

function needsChoice(previous: PageState, saved: Snapshot, mode: Activation, change?: Change) {
  const before = previous.against
  const same = before?.stamp === saved.stamp
  const own = same && !!previous.pending && previous.change?.sequence === change?.sequence
  // A failed shop write leaves the witness in place. Its later disappearance
  // is evidence of another selection, even without a tab change log.
  const removedHere = own && previous.change?.result === 'unconfirmed' && !saved.checked
  if (mode === 'unverified' || saved.blocked || saved.scope === denied) return true
  if (saved.conflict && !removedHere) return true
  if (!before && saved.legacy && !saved.legacy.reserved && !saved.legacy.actor &&
      !saved.legacy.market && !saved.checked && !hasTabLog()) return true
  if (same && before?.checked && before.checked !== saved.checked && !removedHere) return true
  if (same && !saved.legacy && before?.fields !== undefined && before.fields !== saved.fields) return true
  if (previous.against && lostPreference(previous.against.legacy, saved.legacy)) return true
  if (change?.result === 'observed' && lostPreference(change.legacy, saved.legacy)) return true

  // A returning document cannot distinguish a pristine tab from a failed
  // identity change if neither a writable slot nor a change log exists.
  if (same && !saved.checked && !hasTabLog()) {
    // The selecting page knows it removed its own witness. Other pages
    // cannot use the same evidence to revive the old selection.
    const localReload = mode === 'reload' && window.navigation?.currentEntry
    if (!own || (!before?.checked && !localReload)) return true
  }
  if (change && change.sequence !== previous.change?.sequence) {
    if (change.result === 'unconfirmed') return true
    // A fresh page may still use a saved single shop after a failed shop switch.
    if (change.result === 'localShop') return !!previous.against || saved.scope[1] === 'all'
    if (change.result === 'saved') return !!saved.legacy
  }
  // Regaining read access is not a new save. Neither a default nor a
  // reappearing legacy field confirms a choice made without a baseline.
  if (previous.pending && !previous.against) return true
  return previous.uncertain && (!previous.against || !!saved.legacy || previous.against.stamp === saved.stamp)
}

type Preview = { scope: Scope, page: PageState }

function recover(previous: PageState, mode: Activation): Preview {
  const change = latestChange(previous.change)
  function unconfirmed(against?: Baseline): Preview {
    requireChoice()
    const notice: Change = { sequence: (change?.sequence ?? 0) + 1, result: 'unconfirmed' }
    return { scope: denied, page: { against, change: notice, uncertain: true } }
  }
  try {
    // Reserving on return could mask a failed choice followed by a quota change.
    const saved = snapshot(!previous.against && !change)
    const { stamp, legacy } = saved
    const page: PageState = {
      against: baseline(saved),
      change: change ?? { sequence: 1, result: 'observed', legacy },
    }
    if (needsChoice(previous, saved, mode, change)) return unconfirmed(page.against)
    // After ruling out loss, publish any newly observed fields too.
    if (change?.result === 'observed' && change.legacy &&
        (legacy?.actor !== change.legacy.actor || legacy?.market !== change.legacy.market ||
         legacy?.reserved !== change.legacy.reserved)) {
      page.change = { sequence: change.sequence + 1, result: 'observed', legacy }
    }
    if (change?.sequence === previous.change?.sequence && previous.against?.stamp === stamp) {
      page.pending = previous.pending
      if (page.pending) page.against = previous.against
    }
    return { scope: selection(...(page.pending ?? saved.scope)), page }
  } catch {
    return unconfirmed(previous.against)
  }
}

function persist(previous: PageState, scope: Scope): PageState {
  const sequence = (latestChange(previous.change)?.sequence ?? 0) + 1
  let saved: Snapshot | undefined
  try {
    saved = snapshot(true)
    // Do not invalidate a confirmed shop if only the choice write fails.
    const checked = saved.checked ? nonce() : confirm(saved.fields)
    const stamp = encode(scope, saved, sequence, checked)
    sessionStorage.setItem(saved.key, stamp)
    if (sessionStorage.getItem(saved.key) !== stamp) throw new Error('Preview choice was not saved')
    if (saved.checked && checked && !confirm(saved.fields, checked)) throw new Error('Unconfirmed preview choice')
    if (saved.blocked && !checked) sessionStorage.removeItem(checkKey)
    return { against: { stamp, fields: saved.fields, checked }, change: { sequence, result: 'saved' } }
  } catch {
    const against = saved ? baseline(saved) : previous.against
    const localShop = saved && !saved.blocked && !saved.conflict &&
      saved.scope[0] === scope[0] && saved.scope[1] !== 'all'
    if (!localShop) requireChoice()
    const change: Change = { sequence, result: localShop ? 'localShop' : 'unconfirmed' }
    return { against, change, pending: scope }
  }
}

export function createPreviewScope() {
  // Commit the view and its recovery evidence together. Only an explicit
  // selection or a document activation can replace the active scope.
  const active = shallowRef<Preview>({ scope: ['op', 'all'], page: {} })

  let departure = 0
  function read(mode: 'open' | 'restore', local?: PageState): Scope {
    let activation: Activation = mode
    if (mode === 'open') {
      const timing = performance.getEntriesByType?.('navigation')[0] as PerformanceNavigationTiming | undefined
      if (timing?.type === 'reload') activation = 'reload'
    } else if (hasHistoryGap() || (!window.navigation && history.length > departure + 1)) {
      // A cached renderer across origins may see a frozen storage copy.
      // Neither an identical record nor a delayed event proves it is current.
      activation = 'unverified'
    }
    active.value = recover(mode === 'open' ? local ?? {} : active.value.page, activation)
    return active.value.scope
  }

  function save(actor: Actor, market: Market) {
    const scope = selection(actor, market)
    active.value = { scope, page: persist(active.value.page, scope) }
  }

  function suspend() {
    departure = history.length
    const { scope, page } = active.value
    const before = page.against
    if (page.uncertain || page.change?.result === 'unconfirmed') {
      // A guarded choice already requires its original witness. A compact
      // record needs an explicit marker once storage is writable again.
      if (page.uncertain || before?.stamp[1] !== '!') requireChoice()
      return
    }
    if (window.navigation || page.pending || !before || before.checked) return
    try {
      // Retry a transient first reservation before leaving, never on return.
      const saved = snapshot(true)
      if (!saved.blocked && !saved.conflict && saved.checked && saved.stamp === before.stamp) {
        active.value = { scope, page: { ...page, against: baseline(saved) } }
      }
    } catch { /* Leave the page unconfirmed. */ }
  }

  function remember(url?: string) {
    const { page } = active.value
    history.replaceState({ ...history.state, previewChoice: page }, '', url)
    if (page.change && window.navigation?.currentEntry) {
      const current = window.navigation.currentEntry.getState()
      window.navigation.updateCurrentEntry({ state: { ...current, previewChange: page.change } })
    }
  }

  return {
    read, save, remember, suspend,
    actor: computed(() => active.value.scope[0]),
    market: computed(() => active.value.scope[1]),
    reselect: computed(() => !!active.value.page.uncertain),
  }
}

const oldBatch = {
  title: 'B1 说明书 · 第 2 页', excerpt: '15–35 mm',
  text: 'B1 批次适用于厚度 15–35 mm 的平直桌板。仅适用于已证实的 B1 实物或切换前明确供应的旧批。',
}
const newBatch = {
  title: '新批说明书 B2 · 第 2 页', excerpt: '15–32 mm',
  text: 'B2 批次适用于厚度 15–32 mm 的平直桌板，切换前订单须查实际批次。',
}

const tasks = [
  {
    id: 'US-103', workspace: 'goods', shop: 'us', owner: 'op', kind: '规格差异',
    title: '美国站 B 款夹持上限变更', summary: '新批次从 35 mm 调整为 32 mm', due: '10:30', state: '待核对',
    next: '补齐美国站的供货切换依据，再交给审核员确认适用范围。切换前仍按旧批判断。',
    sources: [newBatch, oldBatch],
  },
  {
    id: 'CS-204', workspace: 'cases', shop: 'us', owner: 'cs', kind: '客户来信',
    title: '35 mm 的桌板能安装吗？', summary: '客户未提供实物批次，需要补证', due: '11:00', state: '待补证',
    next: '请客户收货后提供包装上的批次标签。35 mm 只符合 B1 的厚度要求，批次未知时不能承诺安装。',
    sources: [
      { title: '客户来信 · 第 1 封', excerpt: '批次未知', text: 'I have a 35 mm thick desk. Will the B model fit? My package has not arrived yet.' },
      oldBatch, newBatch,
    ],
  },
  {
    id: 'JP-024', workspace: 'cases', shop: 'jp', owner: 'op', kind: '图片纠正',
    title: '日本站详情图仍标注 45 mm', summary: '图片与在售 B 款说明不一致', due: '12:00', state: '待修正',
    next: '仅修正日本站 B 款详情图 2，保留日文人工稿和 A 款说明。',
    sources: [
      { title: '日本站商品页 · 第 2 张图', excerpt: '15–45 mm', text: '天板の厚さ 15～45 mm 対応。' },
      oldBatch,
    ],
  },
  {
    id: 'US-109', workspace: 'goods', shop: 'us', owner: 'qa', kind: '多语文案',
    title: '复核英文商品描述', summary: '确认新稿引用的规格与生效条件', due: '14:30', state: '待复核',
    next: '等待新批适用范围确认。核准前保留当前在售文案。',
    sources: [
      { title: '英文稿 EN-04 · 第 3 句', excerpt: '35 mm', text: 'Fits flat desktops up to 35 mm thick.' },
      newBatch,
    ],
  },
  {
    id: 'JP-117', workspace: 'cases', shop: 'jp', owner: 'qa', kind: '客户来信',
    title: '旧批订单的安装条件', summary: '已收到包装标签，需核对型号', due: '17:30', state: '待确认',
    next: '标签证实为 B1，35 mm 符合厚度要求。仍需核实桌沿空间及承重。',
    sources: [
      { title: '客户来信 · 附件摘要', excerpt: '已确认 B1', text: '包装标签为 CABLE-01 B1。客户确认桌板平整，厚度 35 mm。' },
      oldBatch,
    ],
  },
] satisfies Task[]

export function visibleTasks(actor: Actor, market: Market) {
  const allowed = previewShops[actor]
  return tasks.filter(t => allowed.includes(t.shop) && (market === 'all' || t.shop === market))
}
