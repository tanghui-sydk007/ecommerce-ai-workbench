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

type Baseline = {
  stamp: string
  legacy?: { actor: boolean, market: boolean, reserved: boolean }
}
type Snapshot = Baseline & { key: string, scope: Scope, compact: boolean }
// Only an invalidation notice is shared through same-tab navigation entries.
// Neither a history entry nor its ordering can grant access to a shop.
type Change = { sequence: number, result: 'saved' | 'localShop' | 'unconfirmed' }
type PageState = {
  against?: Baseline, change?: Change, pending?: Scope, uncertain?: boolean
}

const width = 33 // choice plus a fresh id, even after the previous key was deleted
function reserveSlot() {
  for (const size of [width, 2]) {
    try {
      const blank = ' '.repeat(size)
      sessionStorage.setItem(scopeKey, blank)
      return blank
    } catch { /* A full tab may only have room for the compact format. */ }
  }
  return null
}

function snapshot(reserve: boolean): Snapshot {
  let entry = sessionStorage.getItem(scopeKey)
  const actor = sessionStorage.getItem(actorKey)
  const market = sessionStorage.getItem(marketKey)
  // If a full tab had only a legacy preference, it was replaced in place.
  for (const [key, value] of [[scopeKey, entry], [actorKey, actor], [marketKey, market]] as const) {
    if (!value || (value.length !== 2 && (value.length !== width || !/^[0-9a-f]+$/.test(value.slice(1))))) continue
    const scope = choices[value.charCodeAt(0) - firstCode]
    if (scope) return { key, stamp: value, scope, compact: value.length === 2 }
  }
  if (entry?.trim()) {
    const [role, shop, ...extra] = entry.trimEnd().split(':')
    const scope = role && shop && !extra.length ? selection(role, shop) : denied
    return { key: scopeKey, stamp: entry, scope, compact: true }
  }
  if (entry === null && reserve) entry = reserveSlot()
  // Never delete an old preference before a write that may itself fail.
  let key = scopeKey
  if (entry === null) {
    if (actor && actor.length >= 2) key = actorKey
    else if (market && market.length >= 2) key = marketKey
  }
  return {
    key, stamp: JSON.stringify([actor, market]), scope: selection(actor, market),
    compact: key !== scopeKey || entry?.length === 2,
    legacy: { actor: actor !== null, market: market !== null, reserved: entry !== null },
  }
}

function lostPreference(previous: Baseline, saved: Snapshot) {
  if (!saved.legacy) return false
  const before = previous.legacy
  return !before || (before.reserved && !saved.legacy.reserved) ||
    (before.actor && !saved.legacy.actor) || (before.market && !saved.legacy.market)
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

function encode(scope: Scope, saved: Snapshot, sequence: number) {
  const index = choices.findIndex(([role, shop]) => role === scope[0] && shop === scope[1])
  if (index < 0) throw new Error('Unknown preview choice')
  const code = String.fromCharCode(firstCode + index)
  if (saved.compact) {
    // Without room for a full id, the tab change notice also distinguishes
    // successive writes of the same value, including after deletion.
    const revision = saved.stamp.length === 2 ? saved.stamp.charCodeAt(1) + 1 : sequence
    return code + String.fromCharCode(revision % 0xd800)
  }
  const id = crypto.getRandomValues(new Uint32Array(4))
  return code + Array.from(id, n => n.toString(16).padStart(8, '0')).join('')
}

function needsChoice(previous: PageState, saved: Snapshot, change?: Change) {
  if (saved.scope === denied) return true
  if (previous.against && lostPreference(previous.against, saved)) return true
  if (change && change.sequence !== previous.change?.sequence) {
    if (change.result === 'unconfirmed') return true
    // A new page can open a saved single shop, but a returning document
    // cannot assume that the failed switch left its own selection valid.
    if (change.result === 'localShop') return !!previous.against || saved.scope[1] === 'all'
    return !!saved.legacy
  }
  return previous.uncertain && (!previous.against || previous.against.stamp === saved.stamp)
}

export function createPreviewScope() {
  let state: PageState = {}

  function read(mode: 'open' | 'restore', local?: PageState): Scope {
    if (mode === 'open') state = local ?? {}
    try {
      const change = latestChange(state.change)
      // Reserving a replacement before checking for loss would hide it.
      const saved = snapshot(!state.against && !change)
      const uncertain = needsChoice(state, saved, change)
      const same = change?.sequence === state.change?.sequence && state.against?.stamp === saved.stamp
      const pending = same && !uncertain ? state.pending : undefined
      const { stamp, legacy } = saved
      state = { against: { stamp, legacy }, change, pending, uncertain: !!uncertain }
      return uncertain ? denied : selection(...(pending ?? saved.scope))
    } catch {
      state = { ...state, pending: undefined, uncertain: true }
      return denied
    }
  }

  function save(actor: Actor, market: Market) {
    const scope = selection(actor, market)
    const sequence = (latestChange(state.change)?.sequence ?? 0) + 1
    let saved: Snapshot | undefined
    try {
      // Explicit reselection can reserve a new slot after deletion, even at low quota.
      saved = snapshot(true)
      const stamp = encode(scope, saved, sequence)
      sessionStorage.setItem(saved.key, stamp)
      if (sessionStorage.getItem(saved.key) !== stamp) throw new Error('Preview choice was not saved')
      state = { against: { stamp }, change: { sequence, result: 'saved' } }
    } catch {
      const against = saved ? { stamp: saved.stamp, legacy: saved.legacy } : state.against
      const localShop = saved && saved.scope[0] === actor && saved.scope[1] !== 'all'
      const change: Change = { sequence, result: localShop ? 'localShop' : 'unconfirmed' }
      state = { against, change, pending: scope }
    }
  }

  function remember(url?: string) {
    history.replaceState({ ...history.state, previewChoice: state }, '', url)
    if (state.change && window.navigation?.currentEntry) {
      const current = window.navigation.currentEntry.getState()
      window.navigation.updateCurrentEntry({ state: { ...current, previewChange: state.change } })
    }
  }

  return { read, save, remember, get uncertain() { return !!state.uncertain } }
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
