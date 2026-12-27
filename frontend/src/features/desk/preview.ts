import { people, shops, type Actor, type Market, type Shop, type Task } from './model'

// Local preview only. Collaborative tasks and scope come from the server.
export const previewShops: Record<Actor, readonly Shop[]> = {
  op: ['us', 'jp'],
  cs: ['us'],
  qa: ['us', 'jp'],
  admin: [],
  guest: [],
}

// Reserve one fixed-width entry per tab. Replacing it never needs additional
// quota, even when changing from a short actor name to a longer one.
const scopeKey = 'demo.scope'
const longestKey = (values: object) => Math.max(...Object.keys(values).map(key => key.length))
const scopeWidth = longestKey(people) + 1 + longestKey(shops)

export function createPreviewScope() {
  // Ignore only the stale value left by a failed write in this document.
  // Another document in this tab may subsequently save a new restriction.
  let stale: string | null | undefined
  let legacyOnly = false

  function read(mode: 'open' | 'restore') {
    try {
      const saved = sessionStorage.getItem(scopeKey)
      if (saved === stale) return []
      stale = undefined
      if (saved !== null) legacyOnly = false
      if (saved?.trim()) return saved.trimEnd().split(':')

      const legacy = [sessionStorage.getItem('demo.actor'), sessionStorage.getItem('demo.market')]
      if (saved === null) {
        // If no entry could be reserved at startup, an intact legacy pair
        // is still valid. A missing record after a successful save is not.
        if (mode === 'restore') return legacyOnly && legacy.every(Boolean) ? legacy : ['guest']
        try { sessionStorage.setItem(scopeKey, ' '.repeat(scopeWidth)) }
        catch { legacyOnly = true }
      }
      return legacy
    } catch {
      return mode === 'restore' && stale === undefined ? ['guest'] : []
    }
  }

  function save(actor: Actor, market: Market) {
    let previous: string | null = null
    try {
      previous = sessionStorage.getItem(scopeKey)
      if (previous === null && sessionStorage.getItem('demo.actor') && sessionStorage.getItem('demo.market')) {
        // When the store was already full at startup, the two superseded
        // preferences together have enough room for the new selection.
        sessionStorage.removeItem('demo.actor')
        sessionStorage.removeItem('demo.market')
      }
      sessionStorage.setItem(scopeKey, (actor + ':' + market).padEnd(scopeWidth))
      legacyOnly = false
      stale = undefined
    } catch {
      stale = previous
    }
  }

  return { read, save }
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
