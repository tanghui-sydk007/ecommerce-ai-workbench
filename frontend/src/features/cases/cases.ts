export type Kind = 'DRAFT' | 'ADOPT' | 'DISCARD' | 'RECEIPT' | 'END' | 'DEADLINE' | 'LABEL'
export type Assignment = 'TRANSFER' | 'CLAIM' | 'RELEASE'

export interface Item {
  id: string
  ticket: string
  order: string | null
  edition: string | null
  due: string
  messages: number
  owner: string | null
  mine: boolean
  canClaim: boolean
  ended: boolean
}

export interface Inbox {
  staff: Record<string, string>
  needsStaff: boolean
  queue: {
    counts: null | { messages: number, orders: number, verifiedB: number, pending: number,
      unlinked: number, buyers: number, unknownBuyer: number }
    items: Item[]
    canSync: boolean
  }
}

export interface Activity {
  revision: number
  actor: string
  kind: Kind
  ref: string | null
  draft: string | null
  observed: string | null
  at: string
  stale: boolean
}

export interface Detail {
  item: Item
  source: string
  zone: string
  line: string | null
  version: number
  assignment: number
  canTransfer: boolean
  originalDeadlineRef: string
  originalDue: string
  deadlineRef: string
  correctionReason: string | null
  correctionAvailable: boolean
  mail: { message: string, revision: number, excerpt: string, received: string }[]
  policies: { name: string, event: 'ORDER' | 'APPLICATION' | 'UNKNOWN', at: string | null, timeDisputed: boolean, noCoverage: boolean,
    rule: null | { market: string, version: string, basis: string, from: string, until: string | null } }[]
  intake: null | { model: string, language: string, intent: string, product: string, measurement: string | null }
  label: null | { edition: string, lot: string, proof: { reference: string } }
  labelChanged: boolean
  advice: {
    next: string
    publicText: string | null
    basis: string | null
    maximumOnly: boolean
    citations: { decision: string, version: number, evidenceRevision: number, value: string, unit: string }[]
    page: null | { mapping: string, position: string, image: string | null, body: string | null, observed: string }
  }
  history: Activity[]
  missingAtHandoff: Record<number, string>
  handoffs: { revision: number, operation: Assignment | 'INITIALIZE', reason: string,
    at: string, actorId: string, ownerId: string | null }[]
  attachment: string | null
  receiptAvailable: boolean
  canDownload: boolean
  canExport: boolean
  conflict: boolean
}

export const labels = {
  DRAFT: '保存拟答', ADOPT: '采纳拟答', DISCARD: '放弃拟答', LABEL: '核实标签',
  RECEIPT: '核实发送', END: '沟通结束', DEADLINE: '更正期限',
  CLAIM: '认领', TRANSFER: '转交', RELEASE: '退回队列', INITIALIZE: '首次分派',
}

export const reasons: Record<string, string> = {
  MISSING_PROOF: '待核证据', HANDOFF: '转人工复核', ABSENCE: '负责人离岗', CORRECTION: '补证后复查',
  REASSIGNED: '接替原负责人',
}

export function communication(history: Activity[], ended: boolean, mail: Detail['mail'] = []) {
  const recent = [...history].reverse()
  const draft = recent.find(a => ['DRAFT', 'ADOPT', 'DISCARD'].includes(a.kind))
  // A backfilled receipt belongs to the question it covers, regardless of the insertion order.
  const latest = mail.reduce((time, m) => Math.max(time, Date.parse(m.received)), -Infinity)
  const receipt = recent.filter(a => a.kind === 'RECEIPT' && a.ref
    && (!mail.length || (a.observed && Date.parse(a.observed) >= latest)))
    .sort((a, b) => Date.parse(b.observed ?? '') - Date.parse(a.observed ?? ''))[0]
  return {
    draft: draft?.draft ?? '',
    draftStatus: draft?.stale ? '依据已变，需重核' : draft?.kind === 'ADOPT' ? '已采纳'
      : draft?.kind === 'DRAFT' ? '已保存' : draft?.kind === 'DISCARD' ? '已放弃' : '待拟答',
    receipt: receipt?.ref ?? '发送未核实',
    verified: !!receipt,
    result: ended ? '沟通已结束' : '沟通中',
  }
}

export function when(value: string) {
  return new Intl.DateTimeFormat('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit',
    minute: '2-digit', hourCycle: 'h23', timeZone: 'Asia/Tokyo' }).format(new Date(value))
}
