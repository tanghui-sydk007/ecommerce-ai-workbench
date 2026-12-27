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
// The first is a stable private-use code (append only), the second a revision.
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
type Snapshot = Baseline & { key: string, scope: Scope, revision: number }
type Pending = { against: Baseline, scope: Scope }

function snapshot(reserve: boolean): Snapshot {
  let entry = sessionStorage.getItem(scopeKey)
  const actor = sessionStorage.getItem(actorKey)
  const market = sessionStorage.getItem(marketKey)
  // If a full tab had only a legacy preference, it was replaced in place.
  for (const [key, value] of [[scopeKey, entry], [actorKey, actor], [marketKey, market]] as const) {
    const scope = value?.length === 2 && choices[value.charCodeAt(0) - firstCode]
    if (scope && value) return { key, stamp: value, scope, revision: value.charCodeAt(1) }
  }
  if (entry?.trim()) {
    // Previous fixed-width actor:market record.
    const [role, shop, ...extra] = entry.trimEnd().split(':')
    const scope = role && shop && !extra.length ? selection(role, shop) : denied
    return { key: scopeKey, stamp: entry, scope, revision: 0 }
  }
  if (entry === null && reserve) {
    try {
      sessionStorage.setItem(scopeKey, '  ')
      entry = '  '
    } catch { /* No slot yet. Keep the initial selection as the baseline. */ }
  }
  // Never delete a preference before a write that may itself fail.
  let key = scopeKey
  if (entry === null) {
    if (actor && actor.length >= 2) key = actorKey
    else if (market && market.length >= 2) key = marketKey
  }
  return {
    key, stamp: JSON.stringify([actor, market]), scope: selection(actor, market), revision: 0,
    legacy: { actor: actor !== null, market: market !== null, reserved: entry !== null },
  }
}

function lostPreference(previous: Baseline, saved: Snapshot) {
  if (!saved.legacy) return false
  const before = previous.legacy
  return !before || (before.reserved && !saved.legacy.reserved) ||
    (before.actor && !saved.legacy.actor) || (before.market && !saved.legacy.market)
}

export function createPreviewScope() {
  let last: Snapshot | undefined
  let pending: Pending | undefined

  function keepLocal(scope: Scope) {
    if (last) pending = { against: { stamp: last.stamp, legacy: last.legacy }, scope }
  }

  function read(mode: 'open' | 'restore', local?: Pending): Scope {
    try {
      if (mode === 'open') pending = local
      const previous = last ?? pending?.against
      last = snapshot(mode === 'open')
      // A reload must check for lost records just like a cache restore.
      if (previous && lostPreference(previous, last)) keepLocal(denied)
      if (pending?.against.stamp === last.stamp) return selection(...pending.scope)
      pending = undefined
      return selection(...last.scope)
    } catch {
      return denied
    }
  }

  function save(actor: Actor, market: Market) {
    const scope = selection(actor, market)
    try {
      last = snapshot(false)
      const index = choices.findIndex(([role, shop]) => role === scope[0] && shop === scope[1])
      if (index < 0) throw new Error('Unknown preview choice')
      // Advance even on a return to the same shop. Avoid UTF-16 surrogates.
      const revision = (last.revision + 1) % 0xd800
      const stamp = String.fromCharCode(firstCode + index, revision)
      sessionStorage.setItem(last.key, stamp)
      last = { key: last.key, stamp, scope, revision }
      pending = undefined
    } catch {
      keepLocal(scope)
    }
  }

  return { read, save, get pending() { return pending } }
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
