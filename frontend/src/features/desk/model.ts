import type { InjectionKey } from 'vue'

// Task-scoped transport only. The content feature owns the request and response models.
export const displayKey: InjectionKey<<T>(task: Task, mapping: string, body?: object) => Promise<T | undefined>>
  = Symbol('task.display')

// Only synthetic examples. These choices never create an authenticated identity.
export const people = {
  op: { name: '林夏', role: '运营主管' },
  cs: { name: '陈默', role: '客服' },
  qa: { name: '周宁', role: '审核员' },
  admin: { name: '许嘉', role: '管理员' },
  guest: { name: '访客', role: '未授权' },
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

export function searchTasks(rows: Task[], query: string) {
  const key = query.trim().toLowerCase()
  return rows.filter(t => [t.id, t.title, t.summary, t.kind, shops[t.shop], t.owner ? people[t.owner].name : '待认领',
    'CABLE-01 桌下理线架 B 款'].some(term => term.toLowerCase().includes(key)))
}
