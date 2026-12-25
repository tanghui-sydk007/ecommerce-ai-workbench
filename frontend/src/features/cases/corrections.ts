export type ProofKind = 'COMMUNICATION' | 'DISPLAY_CURRENT' | 'DISPLAY_CHANGE' | 'SUBMISSION' | 'MISSHIP'
export type RequirementStatus = 'OPEN' | 'VERIFIED' | 'EXCLUDED'
export type EvidenceKind = 'ACCEPTED' | 'OBSERVATION'
export type Coverage = 'CLEAR' | 'PARTIAL' | 'UNREADABLE' | 'FAILED'
export type DisplayState = 'UNVERIFIED' | 'MATCH' | 'MISMATCH' | 'UNCLEAR' | 'CONFLICT'
export type SubmissionState = 'UNKNOWN' | 'ACCEPTED' | 'CONFLICT'
export type ClosureResult = 'RESOLVED' | 'EXCLUDED' | 'UNRESOLVED_STOPPED'

export interface EvidenceRecord {
  id: string
  kind: EvidenceKind
  source: string
  eventKey: string
  sourceRev: string
  disputed: boolean
  observedValue: string | null
  observedRev: string | null
  operationRef: string | null
  coverage: Coverage
  evidenceRef: string
  observedAt: string
  receivedAt: string
  recordedAt: string
}

export interface EvidenceEvaluation {
  evidenceId: string
  historyOnly: boolean
  note: string
}

export interface CorrectionStatus {
  currentDisplay: DisplayState
  targetDisplay: DisplayState
  submission: SubmissionState
  latestValue: string | null
  asOf: string | null
  currentVerified: boolean
  changeVerified: boolean
  submissionVerified: boolean
  timeline: EvidenceEvaluation[]
}

export interface ClosureView {
  closureId: string
  cycle: number
  result: ClosureResult
  actorId: string
  reason: string
  residualRisk: string | null
  reviewCondition: string | null
  closedAt: string
  reopenedBy: string | null
  reopenedAt: string | null
  reopenReason: string | null
}

export interface CorrectionView {
  id: string
  mapping: string
  slotKey: string
  goalKey: string
  expectedValue: string
  targetRev: string
  operationRef: string | null
  changedAt: string
  ownerId: string
  verifierId: string
  dueAt: string | null
  revision: number
  closed: boolean
  superseded?: boolean
  closedAt: string | null
  reopenCount: number
  linkedCaseCount: number
  status: CorrectionStatus
  evidence: EvidenceRecord[]
  closures: ClosureView[]
  reused: boolean
}

export interface RequirementState {
  requirementId: string
  itemKey: string
  proofKind: ProofKind
  required: boolean
  correctionId: string | null
  storedStatus: RequirementStatus
  excludedReason: string | null
  satisfied: boolean
  pendingGap: string | null
}

export interface ClosureEligibility {
  canResolve: boolean
  canExclude: boolean
  canStopUnresolved: boolean
  missingItems: string[]
}

export interface CaseClosureView {
  caseId: string
  ticket: string
  edition: string | null
  communicationEnded: boolean
  closed: boolean
  activeClosureResult: ClosureResult | null
  reopenCount: number
  eligibility: ClosureEligibility
  requirements: RequirementState[]
  closures: ClosureView[]
}

export interface CommonCauseCandidate {
  mapping: string
  edition: string
  suggestedGoalKey: string
  caseIds: string[]
  distinctOrders: number
  candidateOnly: boolean
  note: string
}

export interface FeedbackRate {
  observedOrders: number
  comparableOrders: number | null
  ratePercent: number | null
  denominatorStatus: 'KNOWN' | 'UNKNOWN'
  note: string
}

export interface CorrectionBoard {
  corrections: CorrectionView[]
  cases: CaseClosureView[]
  candidates: CommonCauseCandidate[]
  feedbackRate: FeedbackRate
}

export const proofKindLabels: Record<ProofKind, string> = {
  COMMUNICATION: '客户沟通结束',
  DISPLAY_CURRENT: '页面现状核实',
  DISPLAY_CHANGE: '指定改版核实',
  SUBMISSION: '渠道受理凭据',
  MISSHIP: '错发实物核实',
}

export const displayStateLabels: Record<DisplayState, string> = {
  UNVERIFIED: '待核实',
  MATCH: '已相符',
  MISMATCH: '不符',
  UNCLEAR: '待复核',
  CONFLICT: '同刻冲突',
}

export const submissionStateLabels: Record<SubmissionState, string> = {
  UNKNOWN: '待受理',
  ACCEPTED: '已受理（不代替前台展示核验）',
  CONFLICT: '回执冲突',
}

export const closureResultLabels: Record<ClosureResult, string> = {
  RESOLVED: '已解决',
  EXCLUDED: '有据排除',
  UNRESOLVED_STOPPED: '未解决停止（不计入解决）',
}
