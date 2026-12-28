import type { Page, Task } from './model'

export interface Route {
  page: Page | 'health'
  mine: boolean
  panel?: string
  mapping?: string
  observation?: string
  place?: string
  ticket?: string
  viaJpCopy?: boolean
  owned?: boolean
  history?: boolean
  target?: { workspace: string, id: string }
}

export function readRoute(hash: string): Route {
  const [path, query] = hash.slice(2).split('?')
  const params = new URLSearchParams(query)
  const [page, ...rest] = (path || 'inbox').split('/')
  if (page === 'health' || page === 'settings') return { page, mine: false }
  if (page !== 'goods' && page !== 'cases' && page !== 'inbox') return { page: 'inbox', mine: false }
  const mine = params.get('mine') === '1'
  if (!rest.length) return { page, mine }
  const from = params.get('from')
  return {
    page: from === 'inbox' || from === 'goods' || from === 'cases' || from === 'settings' ? from : page,
    mine,
    panel: params.get('panel') ?? undefined,
    mapping: params.get('mapping') || undefined,
    place: params.get('place') || undefined,
    ticket: params.get('ticket') || undefined,
    observation: params.get('observation') || undefined,
    viaJpCopy: params.get('via') === 'jp-copy',
    owned: params.get('use') === 'OWNED',
    history: params.get('history') === '1',
    target: { workspace: page, id: rest.join('/') },
  }
}

export function listLink(page: Route['page'], mine = false) {
  return '#/' + page + (mine ? '?mine=1' : '')
}

export function recordLink(task: Task, origin?: Route) {
  const link = '#/' + task.workspace + '/' + task.id
  if (!origin) return link
  return link + '?from=' + origin.page + (origin.mine ? '&mine=1' : '')
}
