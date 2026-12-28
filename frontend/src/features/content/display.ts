import type { InjectionKey } from 'vue'
import type { Task } from '../desk/model'

export const media = { FIELD: '页面字段', IMAGE: '图片区域', SUBTITLE: '字幕时段', QA: '问答条目' }
export const purposes = { CURRENT: '只查现状', CHANGE: '核实指定改版', BOTH: '改版与受理均须核实' }
export const deliveries = {
  UNKNOWN: '结果未知', UNDELIVERED: '未交付', EXPORTED: '本地已导出',
  SUBMITTED: '已提交', ACCEPTED: '渠道已接收', REJECTED: '已拒绝',
}
export const kinds = { OBSERVATION: '页面观察', ...deliveries }
export const methods = { MANUAL: '人工核对', FILE: '来源文件', TRANSCRIPT: '已有转写', ORAL: '口头线索' }
export const ranges = { CLEAR: '完整可辨', PARTIAL: '仅覆盖部分', UNREADABLE: '无法看清', FAILED: '解析失败' }
export const statuses = { UNVERIFIED: '未核实', MATCH: '相符', MISMATCH: '不符', UNCLEAR: '无法核实', CONFLICT: '冲突待核' }

export type Position = { kind: keyof typeof media, slot: string, region?: string | null }
export type Listing = { mapping: string, market: string, sku: string, variant: string }
export type Target = {
  location: Position, locale: string, revision: string, expected: string, basis: string,
  goal: keyof typeof purposes, operation?: string | null, changedAt?: string | null,
}
export type Evidence = Listing & {
  kind: keyof typeof kinds, method: keyof typeof methods, source: string, event: string, sourceRevision: string,
  reference: string, locale: string, location: Position, observedRevision?: string | null, observedAt?: string | null,
  receivedAt: string, value?: string | null, coverage?: keyof typeof ranges | null, operation?: string | null,
}
export type Finding = {
  delivery: keyof typeof deliveries, receiptAt: string | null, display: keyof typeof statuses, current: keyof typeof statuses,
  value: string | null, asOf: string | null, missing: boolean, eligible: boolean, closed: boolean, reopened: number,
}
export type Step = {
  version: number, actor: string, recordedAt: string, evidence: Evidence | null, note: string, after: Finding,
}
export type Item = {
  id: string, target: Target, finding: Finding, until: string | null, history: Step[], observationRef?: string | null,
}
export type Observation = Pick<Target, 'location' | 'goal' | 'locale' | 'expected'> & Pick<Finding, 'display' | 'current'> & {
  reference: string, version: number, listing: Listing, targetRevision: string, observedRevision?: string | null,
  method: keyof typeof methods, sourceRevision: string, observedAt: string, receivedAt: string, value: string, coverage: 'CLEAR',
}
export type Coverage = { listing: Listing, missing: number, match: number, mismatch: number, pending: number }
export type DisplayState = {
  caseReviewTargets?: string[]
  mapping: string, version: number, items: Item[], coverage: Coverage[], duplicate: boolean, staff: Record<string, string>,
}
export type Input = { action: 'CREATE', target: Target } | { action: 'CLOSE', targetId: string }
  | { action: 'RECORD', targetId: string, evidence: Evidence }
export type DisplayChange = Input & { version: number, requestId: string, mapping: string }
export type DisplayResource = (task: Task, mapping: string, body?: DisplayChange) => Promise<DisplayState | undefined>
export const displayKey: InjectionKey<DisplayResource> = Symbol('task.display')

export function place(p: Position) {
  return [media[p.kind], p.slot, p.region && (p.region + (p.kind === 'IMAGE' ? ' px' : ' ms'))].filter(Boolean).join(' · ')
}

export function blank(shop: Listing): Target {
  return {
    location: { kind: 'FIELD', slot: '' }, locale: shop.market === 'JP' ? 'ja-JP' : 'en-US',
    revision: '', expected: '', basis: '', goal: 'CURRENT',
  }
}

export function manual(shop: Listing, target: Target): Evidence {
  return {
    ...shop, location: { ...target.location }, locale: target.locale, kind: 'OBSERVATION', method: 'MANUAL',
    source: '', event: '', sourceRevision: '', reference: '', receivedAt: '', coverage: 'CLEAR', value: '',
  }
}

// Never fill absent file fields from the selected target. Recognition results remain transcripts.
export async function fromFile(file: File): Promise<Evidence> {
  if (file.size > 16384 || !file.name.toLowerCase().endsWith('.json')) throw new Error()
  const raw = JSON.parse(await file.text())
  const location = raw?.location
  if (!location || !Object.hasOwn(media, location.kind) || !Object.hasOwn(kinds, raw.kind)
    || !['FILE', 'TRANSCRIPT'].includes(raw.method)
    || ![location.slot, raw.mapping, raw.market, raw.locale, raw.sku, raw.variant, raw.source,
      raw.event, raw.sourceRevision, raw.reference, raw.receivedAt].every(s => typeof s === 'string' && s.trim())
    || (raw.kind === 'OBSERVATION' && !Object.hasOwn(ranges, raw.coverage))) throw new Error()
  return raw
}
