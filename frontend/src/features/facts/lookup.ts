import type { Lookup, Purpose, ReviewState } from './review'

// A back navigation and a fresh link may have identical URLs. Only the opaque
// entry key goes into browser history. Results and shop grants are always reloaded.
export class ReviewHistory {
  private entries = new Map<string, ReviewSelection>()

  clear() {
    this.entries.clear()
  }

  open(mapping?: string, owned = false) {
    const previous = history.state?.reviewEntry
    const saved = this.entries.get(previous)
    if (saved) return saved
    const key = crypto.randomUUID()
    history.replaceState({ ...history.state, reviewEntry: key }, '')
    const entry = new ReviewSelection(mapping, owned)
    if (previous) entry.warning = '上次试查条件已失效，请重新核对店铺、时刻和实物证明。'
    this.entries.set(key, entry)
    return entry
  }
}

export class ReviewSelection {
  mapping?: string
  showQuery: boolean
  use: Lookup['use']
  at: string
  purpose: Purpose = 'ANSWER'
  attribute = ''
  proofId = ''
  warning = ''

  constructor(mapping?: string, owned = false) {
    this.mapping = mapping
    this.showQuery = owned
    this.use = owned ? 'OWNED' : 'CURRENT'
    this.at = owned ? '' : '2026-12-20T09:05:30+08:00'
  }

  select(mapping: string) {
    this.mapping = mapping
    this.proofId = ''
    this.attribute = ''
  }

  reconcile(page?: ReviewState) {
    if (page && this.mapping && this.mapping !== page.mapping) {
      this.select(page.mapping)
      this.warning = '原店铺已不可用。请重新核对当前店铺、时刻和实物证明。'
    }
    // The same label can occur in both shops or belong to a replacement proof.
    if (this.proofId && !page?.proofs.some(p => p.mapping === page.mapping && p.id === this.proofId)) {
      this.proofId = ''
      this.warning = '原实物证明已不可用。请核对店铺和实物证明。'
    }
    if (!page) return
    this.mapping = page.mapping
    const listing = page.listings.find(l => l.mapping === page.mapping)
    this.attribute ||= listing?.variant === '盒装' ? 'quantity' : 'thickness'
  }
}
