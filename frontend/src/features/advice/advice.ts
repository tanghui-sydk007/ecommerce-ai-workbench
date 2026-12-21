import type { Lookup, Result as Basis, ReviewState } from '../facts/review'

export const languages = { 'zh-CN': '中文', 'en-US': 'English', 'ja-JP': '日本語' }
export const conclusions = { FIT: '厚度符合', OUTSIDE: '超出范围', QUANTITY: '数量核对', ASK: '需追问' }
export type Directory = Pick<ReviewState, 'listings' | 'proofs'>
export interface Question extends Pick<Lookup, 'mapping' | 'use' | 'proofId'> {
  at: string | null
  locale: keyof typeof languages
  text: string
}
export interface Reply {
  conclusion: keyof typeof conclusions
  text: string
  conditions: string[]
  followUp: string
  excerpts: string[]
}
export interface Result {
  reply: Reply | null
  internalReply: Reply | null
  batches: { lot: string, conclusion: Reply['conclusion'] }[]
  basis: Basis
  ruleVersion: string
}
