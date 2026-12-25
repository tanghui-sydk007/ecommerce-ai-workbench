import { createApp, defineComponent, h, nextTick } from 'vue'
import { describe, expect, it, vi } from 'vitest'
import CaseDesk from './features/cases/CaseDesk.vue'
import { useDesk } from './features/collaboration/useDesk'

async function flush() {
  for (let i = 0; i < 4; i++) {
    await Promise.resolve()
    await nextTick()
  }
}

describe('CaseDesk + useDesk integration', () => {
  it('does not abort CaseDetail fetch when CorrectionPanel mounts and does not sign out on GET 400', async () => {
    const abortedUrls: string[] = []
    const originalFetch = globalThis.fetch
    let detailFetched = false
    globalThis.fetch = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      init?.signal?.addEventListener('abort', () => abortedUrls.push(url))
      if (url === '/api/demo/desk') {
        return Promise.resolve(new Response(JSON.stringify({
          actor: 'cs',
          merchant: 'EAST',
          tasks: [],
        }), { status: 200, headers: { 'Content-Type': 'application/json' } }))
      }
      if (url === '/api/demo/cases') {
        return Promise.resolve(new Response(JSON.stringify({
          queue: {
            counts: { messages: 3, orders: 1, verifiedB: 1, pending: 0, unlinked: 0, buyers: 1, unknownBuyer: 0 },
            items: [{
              id: 'case-1', ticket: 'JP-J1', order: 'J1', edition: 'B',
              due: '2026-12-14T00:00:00Z', messages: 3, owner: 'u-cs', mine: true, canClaim: false, ended: false,
            }],
            canSync: false,
          },
          staff: { 'u-cs': '陈默' },
          needsStaff: false,
        }), { status: 200, headers: { 'Content-Type': 'application/json' } }))
      }
      if (url === '/api/demo/cases/case-1') {
        detailFetched = true
        return new Promise(resolve => {
          setTimeout(() => {
            if (init?.signal?.aborted) return
            resolve(new Response(JSON.stringify({
              item: {
                id: 'case-1', ticket: 'JP-J1', order: 'J1', edition: 'B',
                due: '2026-12-14T00:00:00Z', messages: 3, owner: 'u-cs', mine: true, canClaim: false, ended: false,
              },
              source: '日店客服台',
              zone: 'Asia/Tokyo',
              line: 'J1-1',
              lineCount: 1,
              version: 1,
              assignment: 1,
              canTransfer: false,
              originalDeadlineRef: 'JP-J1/期限/1',
              originalDue: '2026-12-14T00:00:00Z',
              deadlineRef: 'JP-J1/期限/1',
              correctionReason: null,
              correctionAvailable: false,
              mail: [{ message: 'jp-1', revision: 1, excerpt: '天板は40 mmです。', received: '2026-12-12T00:00:00Z', line: 'J1-1' }],
              policies: [],
              intake: null,
              label: { edition: 'B', lot: 'LOT-1', proof: { reference: '实物标签/J1-1' } },
              labelChanged: false,
              advice: { next: '答复客户', publicText: '仅支持 35 mm 以下', basis: 'B', maximumOnly: false, citations: [], page: null },
              history: [],
              missingAtHandoff: {},
              handoffs: [],
              attachment: null,
              receiptAvailable: false,
              outcomeAvailable: false,
              canDownload: false,
              canExport: false,
              conflict: false,
            }), { status: 200, headers: { 'Content-Type': 'application/json' } }))
          }, 10)
        })
      }
      if (url.startsWith('/api/demo/cases/corrections?comparableOrders=bad')) {
        return Promise.resolve(new Response('bad', { status: 400 }))
      }
      if (url.startsWith('/api/demo/cases/corrections')) {
        return Promise.resolve(new Response(JSON.stringify({
          corrections: [],
          cases: [],
          candidates: [],
          feedbackRate: {
            observedOrders: 1,
            comparableOrders: null,
            ratePercent: null,
            denominatorStatus: 'UNKNOWN',
            note: '缺少同口径订单分母',
          },
        }), { status: 200, headers: { 'Content-Type': 'application/json' } }))
      }
      return Promise.resolve(new Response('not found', { status: 404 }))
    }) as typeof fetch

    const prevUrl = window.location.href
    window.history.replaceState({}, '', '/?demo=1')
    try {
      let deskApi: ReturnType<typeof useDesk> | undefined
      const Harness = defineComponent({
        setup() {
          const api = useDesk()
          deskApi = api
          return () => api.desk.value
            ? h(CaseDesk, {
                session: api.desk.value,
                target: 'case-1',
                busy: api.busy.value,
                origin: 'cases',
                load: api.caseResource,
                download: api.caseFile,
              })
            : h('div', 'signed-out')
        },
      })
      const host = document.createElement('div')
      document.body.appendChild(host)
      const app = createApp(Harness)
      app.mount(host)

      await deskApi!.signIn('EASTCS-TEST')
      await new Promise(r => setTimeout(r, 40))
      await flush()

      expect(detailFetched).toBe(true)
      expect(abortedUrls).not.toContain('/api/demo/cases/case-1')
      expect(host.textContent).toContain('JP-J1')
      expect(host.textContent).toContain('天板は40 mmです。')
      expect(host.textContent).toContain('共享纠正、证据时间线与独立结案')

      // GET 400 must not sign the user out.
      await deskApi!.caseResource(['corrections'], undefined, { comparableOrders: 'bad' })
      await flush()
      expect(deskApi!.desk.value).toBeTruthy()
      expect(deskApi!.notice.value).toContain('查询参数无效')

      app.unmount()
      host.remove()
    } finally {
      globalThis.fetch = originalFetch
      window.history.replaceState({}, '', prevUrl)
    }
  })
})
