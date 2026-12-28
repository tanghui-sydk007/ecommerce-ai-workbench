import { createApp, h, nextTick, ref } from 'vue'
import { expect, it, vi } from 'vitest'
import UsCases from './UsCases.vue'

const first = {
  item: { id: 'one', ticket: 'T1', order: 'O1', mine: true, due: '2026-12-24T14:00Z', ended: true },
  line: 'O1-1', excerpt: 'First complaint', label: 'physical label', result: 'T1/result',
  supplyKey: 'shown-period', labelLot: 'LOT-2', supply: { lot: 'LOT-2', expected: '32 mm', version: 2 }, canLink: true,
  version: 2, assignment: 1, editable: true, history: [], reopened: 0, canClose: false,
}
const page = {
  task: 'US-103', locationId: 'image-id', observationRef: 'read-id',
  version: 4, reference: 'image/ref', readable: true, slot: 'image-2', region: '40,80,310,90', owner: 'op',
  state: 'MATCH', value: '32 mm', asOf: '2026-12-24T13:30Z', expected: '32 mm', due: first.item.due, linked: 1,
}
const history = [{ cycle: 1, closedAt: '2026-12-24T14:00Z', reason: 'T1/result · v4' }]

async function mount(rows: object[], permission = true) {
  const host = document.createElement('div')
  const load = vi.fn(async (_path: string[], body?: object) => body ? { saved: true } : { rows, canSync: true })
  const app = createApp(UsCases, {
    target: 'us/one', origin: 'cases', busy: false, session: { hasUsCases: permission }, load,
  })
  app.mount(host)
  const text = () => host.textContent
  const button = (name: string) => [...host.querySelectorAll('button')].find(b => b.textContent === name)
  const click = async (name: string, next: object) => {
    rows[0] = next
    const action = button(name)
    expect(action).toBeTruthy()
    action!.click()
    await vi.waitFor(() => expect(load.mock.calls.at(-1)).toEqual([['us']]))
    await nextTick()
  }
  await nextTick()
  await nextTick()
  return { app, load, text, button, click, host }
}

it('uses the original line and the observation version for a separate manual decision', async () => {
  const { app, text, click, load, button } = await mount([first])
  expect(text()).toContain('沟通已结束')
  expect(button('确认本单已解决并结案')).toBeUndefined()
  await click('关联图二核验', { ...first, picture: page, canClose: true })
  expect(load.mock.calls.at(-2)?.[1]).toMatchObject({ action: 'LINK', supplyKey: 'shown-period' })
  expect(text()).toContain('image/ref')
  await click('确认本单已解决并结案', { ...first, picture: page, history, closed: true })
  expect(load.mock.calls.at(-2)).toEqual([['us', 'one'],
    { action: 'CLOSE', requestId: expect.any(String), version: 2, assignment: 1, pageVersion: 4, cycle: 0 }])
  expect(text()).toContain('第 1 次结案')
  expect(button('确认本单已解决并结案')).toBeUndefined()
  app.unmount()
})

it('preserves the previous closure when the page rolls back and never asks to end communication again', async () => {
  const { app, text, button } = await mount([{ ...first, reopened: 1, picture: { ...page, state: 'MISMATCH', value: '35 mm' },
    history: [{ ...history[0], reopenedAt: '2026-12-24T14:07Z', reopenReason: '商品实见回退' }] }])
  expect(text()).toContain('实见不符')
  expect(text()).toContain('商品实见回退')
  expect(text()).toContain('T1/result · v4')
  expect(button('核对本单沟通结束凭据')).toBeUndefined()
  expect(button('确认本单已解决并结案')).toBeUndefined()
  app.unmount()
})

it('replaces only the affected order’s image dependency with a separate shipping check', async () => {
  const pending = { ...first, label: null, supplement: 'O1-1 picking slip' }
  const { app, text, button, click } = await mount([{ ...pending, picture: page }])
  expect(button('确认本单已解决并结案')).toBeUndefined()
  const split = { ...pending, excluded: 'O1-1 confirmed', canVerify: true }
  await click('解除本单错图关联，转查错发', split)
  expect(text()).not.toContain('image/ref')
  expect(button('确认本单已解决并结案')).toBeUndefined()
  await click('核实本单错发', { ...split, verified: true, canClose: true })
  expect(button('确认本单已解决并结案')).toBeTruthy()
  app.unmount()
})

it('makes no request for an unauthorized deep link', async () => {
  const { app, load, text } = await mount([first], false)
  expect(load).not.toHaveBeenCalled()
  expect(text()).not.toContain(first.excerpt)
  app.unmount()
})

it('distinguishes a hidden observation from a missing one and leaves the closure visible', async () => {
  const { app, text } = await mount([{ ...first, picture: { ...page, readable: false },
    history: [{ ...history[0], reason: '商品结案依据当前不可见' }], closed: true }])
  expect(text()).toContain('当前无权查看')
  expect(text()).toContain('第 1 次结案')
  expect(text()).not.toContain('image/ref')
  expect(text()).not.toContain('待实见')
  app.unmount()
})

it('allows an eligible colleague to claim a restored case and re-reads its assignment', async () => {
  const vacant = { ...first, item: { ...first.item, mine: false, canClaim: true } }
  const { app, text, button, click, load } = await mount([vacant])
  expect(text()).toContain('待认领')
  expect(button('关联图二核验')).toBeUndefined()
  await click('认领本单', { ...first, assignment: 2 })
  expect(load.mock.calls.at(-2)).toEqual([['us', 'one'], expect.objectContaining({ action: 'CLAIM', assignment: 1 })])
  expect(button('认领本单')).toBeUndefined()
  expect(button('关联图二核验')).toBeTruthy()
  app.unmount()
})

it('keeps an original read-only even if the recorded owner or claimable flag is still present', async () => {
  for (const mine of [true, false]) {
    const item = { ...first.item, mine, canClaim: !mine, ended: false }
    const { app, button, text } = await mount([{ ...first, item, editable: false, canEnd: true }])
    expect(text()).toContain('只读')
    for (const action of ['关联图二核验', '核对本单沟通结束凭据', '认领本单']) expect(button(action)).toBeUndefined()
    app.unmount()
  }
})

it('removes the previous inbox on navigation until the new permission check completes', async () => {
  const other = { ...first, item: { ...first.item, id: 'two', ticket: 'T2' }, excerpt: 'revoked complaint' }
  const host = document.createElement('div')
  let rows = [first, other]
  const load = async <T,>() => ({ rows, canSync: true }) as T
  const target = ref('us/one')
  const session = ref({ hasUsCases: true })
  const app = createApp(() => h(UsCases, {
    target: target.value, origin: 'cases', busy: false, session: session.value, load,
  }))
  app.mount(host)
  await nextTick()
  await nextTick()
  expect(host.textContent).toContain(first.excerpt)
  target.value = 'us/two'
  await nextTick()
  expect(host.textContent).not.toContain(other.excerpt)
  expect(host.textContent).not.toContain(first.excerpt)
  rows = [first]
  session.value = { hasUsCases: true }
  await vi.waitFor(() => expect(host.textContent).toContain('该工单当前不可用'))
  app.unmount()
})

it('shows the picking slip without linking an unrelated image first', async () => {
  const { app, text, click, button } = await mount([{ ...first, label: null, supplement: 'O1-1 picking slip' }])
  expect(text()).toContain('O1-1 picking slip')
  await click('转查本单错发', { ...first, shipping: true, supplement: 'O1-1 picking slip', canVerify: true })
  expect(button('核实本单错发')).toBeTruthy()
  expect(button('关联图二核验')).toBeUndefined()
  expect(text()).not.toContain('已解除')
  app.unmount()
})

it('re-reads the destination after a switch while the previous write is pending', async () => {
  const host = document.createElement('div')
  const target = ref('us/one')
  const busy = ref(false)
  const session = { hasUsCases: true }
  const other = { ...first, item: { ...first.item, id: 'two', ticket: 'T2' }, excerpt: 'Updated second' }
  let finish!: () => void
  const pending = new Promise<void>(resolve => { finish = resolve })
  async function load<T>(_path: string[], body?: object) {
    if (!body) return { rows: [first, other], canSync: true } as T
    busy.value = true
    await pending
    busy.value = false
    return undefined
  }
  const app = createApp(() => h(UsCases, { origin: 'cases', target: target.value, busy: busy.value, session, load }))
  app.mount(host)
  await vi.waitFor(() => expect(host.textContent).toContain(first.excerpt))
  const button = [...host.querySelectorAll('button')].find(b => b.textContent === '关联图二核验')
  button!.click()
  await nextTick()
  target.value = 'us/two'
  await nextTick()
  expect(host.textContent).not.toContain(first.excerpt)
  expect(host.textContent).not.toContain(other.excerpt)
  finish()
  await vi.waitFor(() => expect(host.textContent).toContain(other.excerpt))
  expect(host.textContent).not.toContain(first.excerpt)
  app.unmount()
})

it('复核只提交这单看到的新供货，回读保留旧依据，仍需本期实见', async () => {
  const changed = { ...first, canLink: false, canReview: true, targetChanged: true, picture: page,
    supplyKey: 'restored-period', supply: { lot: 'LOT-2', expected: '32 mm', version: 4 } }
  const { app, button, load, click, text } = await mount([changed])
  expect(button('确认本单已解决并结案')).toBeUndefined()
  await click('复核并更新本单关联', { ...changed, picture: { ...page, version: 0, state: 'UNVERIFIED' },
    targetChanged: false, canReview: false, reviews: ['原供货 v2 → 现供货 v4'] })
  expect(load.mock.calls.at(-2)?.[1]).toMatchObject({ action: 'REVIEW', version: 2,
    assignment: 1, cycle: 0, pageVersion: 4, supplyKey: 'restored-period' })
  expect(text()).toContain('原供货 v2 → 现供货 v4')
  expect(button('确认本单已解决并结案')).toBeUndefined()
  expect(button('复核并更新本单关联')).toBeUndefined()
  app.unmount()
})

it('混供和实物不符时均不提供更新关联或结案入口', async () => {
  for (const supply of [{ gap: '混供待核' }, { lot: 'LOT-1', expected: '35 mm', version: 3 }]) {
    const { app, button, text } = await mount([{ ...first, canLink: false, canReview: false, targetChanged: true,
      picture: { ...page, basis: 'LOT-2 · 32 mm · 原时段' }, supply }])
    expect(text()).toContain('LOT-2 · 32 mm · 原时段')
    expect(button('复核并更新本单关联')).toBeUndefined()
    expect(button('确认本单已解决并结案')).toBeUndefined()
    app.unmount()
  }
})

it('distinguishes the physical label from a changing supply window and links only authorized evidence', async () => {
  const missing = await mount([{ ...first, canLink: false, supply: { gap: '待核供货' } }])
  expect(missing.text()).toContain('待核供货')
  expect(missing.text()).not.toContain('32 mm')
  expect(missing.button('关联图二核验')).toBeUndefined()
  missing.app.unmount()
  const linked = await mount([{ ...first, picture: page, supply: { lot: 'LOT-3', expected: '30 mm', version: 3 },
    targetChanged: true }])
  expect(linked.text()).toContain('现售 LOT-3')
  expect(linked.text()).toContain('已核 B / LOT-2')
  expect(linked.text()).toContain('暂不能结案')
  const urls = [...linked.host.querySelectorAll('.proof-links a')].map(a => a.getAttribute('href'))
  expect(urls[0]).toContain('ticket=one&panel=display&place=image-id')
  expect(urls[1]).toContain('ticket=one&panel=observation&observation=read-id')
  linked.app.unmount()
  const denied = await mount([{ ...first, picture: { ...page, readable: false } }])
  expect(denied.host.querySelector('.proof-links')).toBeNull()
  denied.app.unmount()
})
