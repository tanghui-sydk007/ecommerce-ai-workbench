export type Format = 'CSV' | 'TEXT' | 'MANUAL'
export type Outcome = 'VALID' | 'DUPLICATE' | 'UNMATCHED' | 'FAILED'

export interface Row {
  id: string
  batchId: string
  actorId?: string
  line: number
  raw: string
  recordKey: string | null
  sku: string | null
  variant: string | null
  lot: string | null
  attribute: string | null
  rawValue: string | null
  unit: string | null
  level: string | null
  qualifiers: string | null
  normalizedValue: string | null
  normalizedUnit: string | null
  warning: string | null
  error: string | null
  outcome: Outcome
  sourceVersion: number | null
  evidenceRevision: number | null
  previousId: string | null
  duplicateOf: string | null
  conflict: boolean
  current: boolean
  active: boolean
}

export interface Batch {
  id: string
  version: number
  fileName: string
  format: Format
  at: string
  rows: Row[]
}

export interface Ledger {
  version: number
  batches: Batch[]
  candidates: Row[]
}

export interface Submission {
  version: number
  requestId: string
  format: Format
  fileName: string
  content: string
  retryOf: string | null
}

export const outcomes = { VALID: '有效', DUPLICATE: '重复', UNMATCHED: '待匹配', FAILED: '失败' }
export const attributes = new Map([['thickness', '厚度'], ['quantity', '数量'], ['color', '颜色']])
export const levels = new Map([['product', '商品'], ['box', '每盒'], ['order', '整单']])
export function field(row: Row) {
  if (row.attribute === 'note') return '原文待核'
  return row.attribute ? attributes.get(row.attribute) ?? row.attribute : '未提取'
}
export function level(row: Row) {
  return row.level ? levels.get(row.level) ?? row.level : '层级待核'
}
export function original(row: Row) {
  return row.rawValue ? [row.rawValue, row.unit].filter(Boolean).join(' ') : '缺少原值'
}
export function normalized(row: Row) {
  return row.normalizedValue ? [row.normalizedValue, row.normalizedUnit].filter(Boolean).join(' ') : '待核'
}

export const header = 'record,sku,variant,lot,attribute,value,unit,level,qualifiers'
export const examples = {
  CSV: [
    header,
    'manual-1,CABLE-01,B,B1,厚度,3.5,cm,商品,厚度上限',
    'manual-2,CABLE-01,B,B1,厚度,35,mm,商品,厚度上限',
    'supplier-1,CABLE-01,B,B1,厚度,36,mm,商品,厚度上限',
    'manual-1,CABLE-01,B,B1,厚度,3.5,cm,商品,厚度上限',
    'manual-3,CABLE-01,B,B2,厚度,15.5–32,mm,商品,含两端',
    'color-1,,,B1,颜色,黑色,,商品,仅核对颜色',
    'limit-1,CABLE-01,B,B2,厚度,32,,商品,不得据此承诺安装',
    'box-1,REFILL-01,盒装,旧包装,数量,4,枚,每盒,单盒',
    'order-1,REFILL-01,盒装,旧包装,数量,8,枚,整单,两盒',
    'bad-1,CABLE-01,B,B1,厚度,,mm,商品,数值待补',
  ].join('\n'),
  TEXT: [
    'guide-1 | L-US | B1 | 桌板厚度 15 至 35 毫米，含两端。',
    'guide-2 | L-JP | B2 | 厚度上限 32 mm',
    'pack | L-BOX | 新包装 | 每盒 2 枚',
  ].join('\n'),
}

export const timeline = [
  header,
  'guide1,CABLE-01,B,LOT-1,厚度,15–35,mm,商品,含两端',
  'guide2,CABLE-01,B,LOT-2,厚度,15–32,mm,商品,含两端',
  'color1,CABLE-01,B,LOT-1,颜色,黑色,,商品,外观',
  'color2,CABLE-01,B,LOT-2,颜色,黑色,,商品,外观',
  'box1,REFILL-01,盒装,旧包装,数量,4,枚,每盒,旧包装',
  'box2,REFILL-01,盒装,新包装,数量,2,枚,每盒,新包装',
].join('\n')
