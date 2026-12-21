import { field, normalized, type Ledger, type Row } from './imports'

export const purposes = { CONTENT: '出稿', ANSWER: '答复', INTERNAL: '内部核对' }
export const actions = { APPROVE: '采纳', REJECT: '驳回', RETURN: '退回', CORRECT: '追溯纠错', REVOKE: '撤销', SUSPEND: '暂停' }
export const uses = { CURRENT: '现售供货', OWNED: '已售实物', HISTORY: '历史款式' }
export type Purpose = keyof typeof purposes
export type Part = 'FULL' | 'MAX'
export type Action = keyof typeof actions
export interface Listing { mapping: string, sku: string, variant: string, market: string }
export interface Interval { from: string, until: string | null }
interface Event extends Interval {
  version: number
  mapping: string
  reason: string
}
interface RecordInfo {
  id: string
  actorId: string
  at: string
}
interface Review extends Event {
  action: Action
  rowId: string
  lot: string
  purposes: Purpose[]
  part: Part
  predecessorId: string | null
}
export interface Decision extends Review, RecordInfo {
  attribute: string
  level: string
  value: string | null
  unit: string | null
  sourceVersion: number
  evidenceRevision: number
  authorityId?: string | null
  selfReview?: boolean
  grants: (Interval & { purpose: Purpose })[]
}
interface Supply extends Event { evidenceId: string, lots: string[] }
export interface SupplyWindow extends Supply, RecordInfo { active: boolean }
export type Change = { requestId: string } & (Supply | (Review & { importVersion: number }))
export interface ReviewState {
  mapping: string
  actorId: string
  staff: Record<string, string>
  listings: Listing[]
  proofs: { id: string, mapping: string, lot: string, label: string }[]
  imports: Ledger
  reviews: { version: number, decisions: Decision[] }
  supply: { version: number, windows: SupplyWindow[], history: SupplyWindow[] }
}
export interface Lookup {
  mapping: string
  attribute: string
  purpose: Purpose
  at: string
  use: keyof typeof uses
  proofId: string | null
}
export interface Result extends Lookup {
  supplyVersion: number
  lots: string[]
  decisions: Decision[]
  pending: string
  window: SupplyWindow | null
}
export interface Scope {
  state: ReviewState
  listing: Listing
  rows: Row[]
  busy: boolean
}
export function rowLabel(r: Row) {
  return [r.recordKey, r.lot || '批次待核', field(r), normalized(r)].join(' · ')
}
export function author(state: ReviewState, actorId: string) {
  return state.staff[actorId] ?? '经授权人员'
}
export function time(value: string) {
  return value.replace('T', ' ').replace(/\.\d+Z$/, 'Z').replace(/(Z|[+-]\d\d:\d\d)$/, ' $1')
}
export function period({ from, until }: Interval) {
  return time(from) + (until ? ' 至 ' + time(until) : ' 起')
}
export function validPeriod(from: string, until: string) {
  return Number.isFinite(Date.parse(from)) && (!until || Date.parse(until) > Date.parse(from))
}
export function offsetInput(value: string) {
  const match = /^(.+?)(Z|[+-]\d\d:\d\d)$/.exec(value)
  return { local: match?.[1] ?? '', offset: match?.[2] === 'Z' ? '+00:00' : match?.[2] ?? '+08:00' }
}
export function stamp(local: string, offset: string) {
  if (!local || !/^[+-](?:(?:0\d|1[0-7]):[0-5]\d|18:00)$/.test(offset)) return ''
  return local + (local.length === 16 ? ':00' : '') + offset
}
export function activeDecisions(state: ReviewState) {
  return state.reviews.decisions.filter(d => d.grants?.length)
}
