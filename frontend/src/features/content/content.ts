export const fields = { title: '标题', feature: '卖点', spec: '参数', condition: '使用限制' }
export type Field = keyof typeof fields
export type Draft = Record<Field, string>
export interface Edit {
  base: Draft
  version: number
  draft: Draft
  selection?: { id: string, keys: Field[] }
}

type Shop = { mapping: string }
export type ShopDirectory = { listings: Shop[], editableShops?: string[] } | { shops: { listing: Shop }[] } | { coverage: { listing: Shop }[] }

// One assignment, including read-only reviewers. Only the editor populates edits.
export class CopySession {
  readonly edits = new Map<string, Edit>()
  readonly excluded = new Set<string>()
  mapping?: string

  observe(page: ShopDirectory) {
    const listings = 'listings' in page ? page.listings
      : ('shops' in page ? page.shops : page.coverage).map(row => row.listing)
    this.limitTo(listings.map(l => l.mapping))
    if ('editableShops' in page && page.editableShops) this.limitEdits(page.editableShops)
  }

  limitEdits(allowed: string[]) {
    for (const key of this.edits.keys()) if (!allowed.includes(key)) this.edits.delete(key)
  }

  // This callback belongs to one SAVE, independent of the life of its editor.
  // null means this write was forbidden, not that reading the shop was forbidden.
  saving(change?: Change) {
    if (change?.operation !== 'SAVE' || !change.draft) return
    const { mapping, draft, version } = change
    const edit = this.edits.get(mapping)
    if (!edit) return
    return (page: State | null) => {
      if (this.edits.get(mapping) !== edit) return
      if (!page) {
        this.edits.delete(mapping)
        return
      }
      if (page.mapping !== mapping || !page.draft || page.version !== version + 1 ||
          page.draftVersion !== edit.version + 1 || !page.editableShops.includes(mapping)) return
      const saved = savedEdit(page)
      // Use the canonical server text. Retain any edits made after dispatch.
      if (!same(edit.draft, draft)) saved.draft = edit.draft
      this.edits.set(mapping, saved)
    }
  }

  discard(mapping: string | undefined, scope: 'directory' | 'materials') {
    // A denied material read need not revoke copy review. Retain only the
    // preference until the next live directory confirms which shops remain.
    if (scope === 'directory' && (!mapping || mapping === this.mapping)) this.mapping = undefined
    for (const key of mapping ? [mapping] : Object.keys(targets)) {
      this.excluded.add(key)
      this.edits.delete(key)
    }
  }

  limitTo(visible: string[]) {
    // The copy directory only covers these two listings. It cannot revoke a separate
    // historical or packaging listing in the review directory.
    for (const mapping of visible) this.excluded.delete(mapping)
    for (const mapping of Object.keys(targets)) if (!visible.includes(mapping)) this.excluded.add(mapping)
    this.limitEdits(visible)
    if (this.mapping && !visible.includes(this.mapping)) this.mapping = undefined
  }
}

export const positions = Object.keys(fields) as Field[]
export const targets: Record<string, string> = { 'L-US': '美国站 · 英语', 'L-JP': '日本站 · 日语' }

// Only a confirmed shop denial is null. Superseded reads return undefined.
export type ShopRead<T> = T | null | undefined

// Only navigation may choose another shop. A saved mapping is a preference, never a grant.
// The unqualified read returns a live directory and one authorized page. Review also lists
// old products and packaging, neither of which can stand in for the other active copy shop.
export async function openShop<T extends { mapping: string, listings: { mapping: string }[] }>(
  load: (mapping?: string) => Promise<ShopRead<T>>, preferred: string | undefined,
  current: () => boolean,
) {
  function accept(page: ShopRead<T>) {
    if (!page || !current()) return
    if (page.listings.some(l => l.mapping === page.mapping)) return page
  }
  const first = accept(await load())
  if (!first) return
  if (!preferred || preferred === first.mapping) return first
  const visible = first.listings.map(l => l.mapping)
  const next = visible.includes(preferred) ? preferred
    : Object.hasOwn(targets, preferred) ? visible.find(m => Object.hasOwn(targets, m)) : undefined
  if (!next) return
  if (next === first.mapping) return first
  const selected = await load(next)
  if (!current() || selected === undefined) return
  if (selected) return selected.mapping === next ? accept(selected) : undefined
  // A grant can disappear between reads. Recheck once, never reuse the earlier snapshot.
  const fresh = accept(await load())
  if (fresh && Object.hasOwn(targets, next) && Object.hasOwn(targets, fresh.mapping)
    && !fresh.listings.some(l => l.mapping === next)) return fresh
}

export const statuses = { READY: '候选已就绪', TIMEOUT: '生成超时', LATE: '迟到结果，仅供对比', STALE: '旧候选，仅供对比' }
export const checks = { PASS: '通过', REVIEW: '需复核', BLOCK: '阻断' }

export interface Reference {
  mapping: string
  lot: string
  attribute: string
  decisionId: string
  rowId: string
  sourceVersion: number
  evidenceRevision: number
  value: string
  unit: string
}
export interface Checklist {
  checkedAt: string
  shops: {
    listing: State['listings'][number]
    supply: { version: number, lots: string[], from: string, until: string | null,
      evidenceId: string, reason: string, active: boolean } | null
    draftVersion: number
    rows: { field: Field, text: string, action: 'CHANGE' | 'KEEP' | 'NEEDS_EVIDENCE',
      reason: string, saved: Reference[], current: Reference[] }[]
  }[]
}
export interface Line {
  field: Field
  status: keyof typeof checks
  reason: string
  refs: Reference[]
}

export interface Report {
  blocked: boolean
  lines: Line[]
  ruleVersion: string
}
export interface Run {
  id: string
  status: keyof typeof statuses
  draft: Draft | null
  at: string
}
export interface Delivery {
  id: string
  draftVersion: number
  name: string
  at: string
  available: boolean
  actorId: string
  readers: string[]
  affectedFields: Field[]
  report: Report
}
export interface State {
  assignmentRevision: number
  mapping: string
  editableShops: string[]
  version: number
  draftVersion: number
  draft: Draft | null
  report: Report | null
  savedReport: Report | null
  staff?: Record<string, string>
  confirmed: boolean
  requiresReview: boolean
  canConfirm: boolean
  generationBlock: string
  exportReady: boolean
  runs: Run[]
  deliveries: Delivery[]
  listings: { mapping: string, sku: string, variant: string, market: string }[]
}
export interface Change {
  assignmentRevision?: number
  requestId: string
  mapping: string
  version: number
  operation: 'GENERATE' | 'SAVE' | 'CONFIRM' | 'EXPORT' | 'TIMEOUT' | 'LATE'
  draft: Draft | null
  runId: string | null
}

export function copy(draft: Draft | null): Draft {
  return draft ? { ...draft } : { title: '', feature: '', spec: '', condition: '' }
}
export function savedEdit(next: State): Edit {
  return { version: next.draftVersion, draft: copy(next.draft), base: copy(next.draft) }
}
export function same(left: Draft, right: Draft) {
  return positions.every(field => left[field] === right[field])
}
export function validLine(text: string) {
  return text.trim().length <= 300 && !/[\p{Cc}\p{Cf}\p{Zp}\p{Zl}]/u.test(text)
}
export function parseDraft(text: string): Draft | undefined {
  const lines = text.replace(/\r\n?/g, '\n').split('\n')
  if (lines.length === 5 && !lines[4]) lines.pop()
  if (lines.length !== 4 || !lines.every(validLine) || !lines[0]?.trim()) return
  return { title: lines[0], feature: lines[1]!, spec: lines[2]!, condition: lines[3]! }
}
const format = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'medium', hour12: false })
export function when(instant: string) {
  return format.format(new Date(instant))
}


export function actorName(state: State, id: string) {
  return state.staff?.[id] ?? '经授权人员'
}
export function sameSource(source: Reference, current: Reference | undefined) {
  return current?.decisionId === source.decisionId && current.rowId === source.rowId &&
    current.lot === source.lot && current.sourceVersion === source.sourceVersion &&
    current.evidenceRevision === source.evidenceRevision && current.mapping === source.mapping &&
    current.value === source.value && current.unit === source.unit
}
