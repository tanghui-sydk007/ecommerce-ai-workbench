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
  lineCount: number
  version: number
  assignment: number
  canTransfer: boolean
  originalDeadlineRef: string
  originalDue: string
  deadlineRef: string
  correctionReason: string | null
  correctionAvailable: boolean
  mail: { message: string, revision: number, excerpt: string, received: string, line: string | null }[]
  policies: { name: string, event: 'ORDER' | 'APPLICATION' | 'UNKNOWN', at: string | null, timeDisputed: boolean, noCoverage: boolean,
    rule: null | { market: string, version: string, basis: string, from: string, until: string | null } }[]
  intake: null | { model: string, language: string, intent: string, product: string, measurement: string | null, needsReview: boolean }
  label: null | { edition: string, lot: string, proof: { reference: string } }
  labelChanged: boolean
  advice: {
    next: string
    publicText: string | null
    basis: string | null
    maximumOnly: boolean
    resolved?: boolean
    citations: { decision: string, version: number, evidenceRevision: number, value: string, unit: string }[]
    page: null | { mapping: string, position: string, image: string | null, body: string | null, observed: string }
  }
  history: Activity[]
  missingAtHandoff: Record<number, string>
  handoffs: { revision: number, operation: Assignment | 'INITIALIZE', reason: string,
    at: string, actorId: string, ownerId: string | null }[]
  attachment: string | null
  receiptAvailable: boolean
  outcomeAvailable: boolean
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

// Parse the offset with Date, but preserve the source's fractional second at PostgreSQL precision.
function micros(value: string) {
  const fraction = /\.(\d+)/.exec(value)?.[1] ?? ''
  const whole = Date.parse(value.replace(/\.\d+/, ''))
  return Number.isFinite(whole)
    ? BigInt(whole) * 1000n + BigInt(fraction.padEnd(6, '0').slice(0, 6)) : null
}

function currentReceipt(recent: Activity[], mail: { received: string }[]) {
  let latest: bigint | null = null
  for (const message of mail) {
    const time = micros(message.received)
    if (time === null) return
    if (latest === null || time > latest) latest = time
  }
  // A backfilled receipt belongs to the question it covers, regardless of the insertion order.
  let receipt: Activity | undefined
  let newest: bigint | null = null
  for (const event of recent) {
    if (event.kind !== 'RECEIPT' || !event.ref) continue
    const time = event.observed ? micros(event.observed) : null
    if (latest !== null && (time === null || time < latest)) continue
    if (!receipt || (time !== null && (newest === null || time > newest))) {
      receipt = event
      newest = time
    }
  }
  return receipt
}

export function communication(history: Activity[], ended: boolean, mail: { received: string }[] = []) {
  const recent = [...history].reverse()
  const draft = recent.find(a => ['DRAFT', 'ADOPT', 'DISCARD'].includes(a.kind))
  const receipt = currentReceipt(recent, mail)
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
