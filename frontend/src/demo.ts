// Only synthetic examples. These choices never create an authenticated identity.
export const people = {
  op: { name: '林夏', role: '运营主管', shops: ['us', 'jp'] },
  cs: { name: '陈默', role: '客服', shops: ['us'] },
  qa: { name: '周宁', role: '审核员', shops: ['us', 'jp'] },
  admin: { name: '许嘉', role: '管理员', shops: [] },
  guest: { name: '访客', role: '未授权', shops: [] },
} as const
export type Actor = keyof typeof people
export const shops = { all: '全部店铺', us: '美国站', jp: '日本站' }
export type Shop = Exclude<keyof typeof shops, 'all'>
export type Market = keyof typeof shops
export const pages = { inbox: '我的待办', goods: '商品与内容', cases: '问题处理', settings: '管理设置' }
export type Page = keyof typeof pages
export type Queue = Exclude<Page, 'settings'>

export interface Source {
  title: string
  excerpt: string
  text: string
}

export interface Task {
  id: string
  workspace: 'goods' | 'cases'
  shop: Shop
  owner: Actor | null
  kind: '规格差异' | '客户来信' | '图片纠正' | '多语文案'
  title: string
  summary: string
  due: string
  state: string
  next: string
  sources: Source[]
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
  const allowed: readonly Shop[] = people[actor].shops
  return tasks.filter(t => allowed.includes(t.shop) && (market === 'all' || t.shop === market))
}

export function searchTasks(rows: Task[], query: string) {
  const key = query.trim().toLowerCase()
  return rows.filter(t => [t.id, t.title, t.summary, t.kind, shops[t.shop], t.owner ? people[t.owner].name : '待认领',
    'CABLE-01 桌下理线架 B 款'].some(term => term.toLowerCase().includes(key)))
}
