import { createApp, h, shallowRef } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import type { Task } from '../desk/model'
import DisplayDesk from './DisplayDesk.vue'
import ObservationPage from './ObservationPage.vue'
import { blank, fromFile, manual, type DisplayResource, type DisplayState, type Evidence, type Observation } from './display'

const task: Task = {
  id: 'US-103', workspace: 'goods', shop: 'us', owner: 'op', kind: '规格差异',
  title: '核对页面', summary: '', due: '', state: '待核对', next: '', sources: [],
}
const shop = { mapping: 'L-JP', market: 'JP', sku: 'CABLE-01', variant: 'B' }
const target = { ...blank(shop), expected: '35 mm', basis: 'guide#2', revision: 'V2',
  location: { kind: 'IMAGE' as const, slot: 'image-2', region: '0,40,150,120' } }
const sample: Evidence = {
  ...manual(shop, target), method: 'FILE', source: '日店', reference: 'archive/one', sourceRevision: 'A',
  event: 'one', receivedAt: '2026-12-12T11:05:00+09:00', value: '35 mm',
}
const after = {
  display: 'UNVERIFIED' as const, delivery: 'ACCEPTED' as const, receiptAt: sample.receivedAt,
  current: 'UNVERIFIED' as const, value: null, asOf: null, closed: false, missing: true, eligible: false, reopened: 0,
}
const state: DisplayState = {
  mapping: shop.mapping, version: 2, duplicate: false, staff: { reviewer: '林夏' },
  coverage: [{ listing: shop, missing: 1, match: 0, mismatch: 0, pending: 0 }],
  items: [{ id: 'first', target, until: null, finding: after,
    history: [{ version: 2, recordedAt: sample.receivedAt, actor: 'reviewer', note: '只确认受理', after, evidence: null }] }],
}

const settle = () => new Promise(resolve => setTimeout(resolve, 0))
const button = (label: string) => [...document.querySelectorAll('button')].find(b => b.textContent.trim() === label)
const load = vi.fn<DisplayResource>()
let app: ReturnType<typeof createApp> | undefined
async function mount(editable = true) {
  load.mockResolvedValueOnce(state)
  app = createApp(() => h(DisplayDesk, { task, editable, busy: false, initial: shop.mapping, load,
    observationUrl: '#/goods/US-103?panel=observation' }))
  app.mount(document.body)
  await settle()
}

afterEach(() => {
  app?.unmount()
  app = undefined
  document.body.replaceChildren()
  load.mockReset()
})

it('separates receipt, display and history and does not enable close on a receipt alone', async () => {
  await mount()
  expect(button('复制售后链接')).toBeUndefined()
  expect(document.querySelector('[data-testid=receipt]')?.textContent).toBe('渠道已接收')
  expect(document.querySelector('[data-testid=display]')?.textContent).toBe('未核实')
  expect(document.querySelector('details')?.textContent).toContain('林夏')
  expect(document.querySelector('details')?.textContent).toContain('按当前规则复算至此')
  expect(button('完成位置核验')?.disabled).toBe(true)
  expect(document.querySelector('.reading')?.textContent).toContain('重开')
  expect(document.querySelector('.reading')?.textContent).not.toContain('工单')
  button('登记证据')!.click()
  await settle()
  expect(button('保存证据')?.disabled).toBe(true)
  expect(document.querySelector('input[placeholder=无法识别请留空]')?.getAttribute('value')).toBeNull()
  expect(load).toHaveBeenCalledTimes(1)
})

it('shares the locator only and keeps a usable link when the clipboard is unavailable', async () => {
  await mount(false)
  load.mockResolvedValueOnce({ ...state, items: [{ ...state.items[0]!, observationRef: 'ref' }] })
  button('重新读取')!.click()
  await settle()
  button('复制售后链接')!.click()
  await settle()
  const url = new URL(document.querySelector('a')!.href)
  expect(url.search).toBe('?demo=1')
  expect(url.hash).toBe('#/goods/US-103?panel=observation&mapping=L-JP&observation=ref')
  expect(document.body.textContent).toContain('未能自动复制')
})

it('waits for the desk, ignores a superseded response and removes the old value on denial', async () => {
  const shown: Observation = {
    reference: 'A', version: 3, listing: shop, location: target.location, goal: 'BOTH', locale: 'ja-JP',
    targetRevision: 'V2', expected: '33 mm', method: 'FILE', sourceRevision: 'B', observedAt: '2026-12-12T11:00:00+09:00',
    receivedAt: sample.receivedAt, value: '35 mm', coverage: 'CLEAR', display: 'UNVERIFIED', current: 'MATCH',
  }
  const reference = shallowRef('A')
  const busy = shallowRef(true)
  let resolve!: (record: Observation) => void
  const read = vi.fn<() => Promise<Observation | undefined>>()
    .mockImplementationOnce(() => new Promise<Observation>(ok => { resolve = ok }))
    .mockResolvedValueOnce({ ...shown, reference: 'B', value: '32 mm', current: 'MISMATCH' })
    .mockResolvedValueOnce(undefined)
  app = createApp(() => h(ObservationPage, { task, mapping: shop.mapping, reference: reference.value,
    busy: busy.value, load: read, returnUrl: '#/goods/US-103' }))
  app.mount(document.body)
  expect(read).not.toHaveBeenCalled()
  busy.value = false
  await settle()
  expect(read).toHaveBeenCalledWith(shop.mapping, 'A')
  reference.value = 'B'
  await settle()
  resolve(shown)
  await settle()
  expect(document.body.textContent).not.toContain('35 mm')
  expect(document.body.textContent).toContain('32 mm')
  expect(document.body.textContent).toContain('未核实')
  button('重新核对')!.click()
  await settle()
  expect(document.body.textContent).not.toContain('32 mm')
  expect(document.body.textContent).toContain('引用不可用')
})

it('clears protected details after a denied read and hides edits for a peer', async () => {
  await mount(false)
  expect(document.body.textContent).toContain('guide#2')
  expect(button('新增核验位置')).toBeUndefined()
  expect(button('登记证据')).toBeUndefined()
  load.mockResolvedValueOnce(undefined)
  button('重新读取')!.click()
  await settle()
  expect(document.body.textContent).not.toContain('guide#2')
  expect(document.body.textContent).not.toContain('image-2')
})

it('reads only structured excerpts without substituting target, revision or time', async () => {
  const parse = (changes: object, name = 'excerpt.json') => fromFile({
    name, size: 300, text: async () => JSON.stringify({ ...sample, ...changes }),
  } as File)
  await expect(parse({})).resolves.toEqual(sample)
  await expect(parse({ method: 'TRANSCRIPT', variant: 'A' })).resolves.toMatchObject({ variant: 'A', method: 'TRANSCRIPT' })
  await expect(parse({ method: 'API' })).rejects.toThrow()
  await expect(parse({ location: null })).rejects.toThrow()
  await expect(parse({ mapping: '' })).rejects.toThrow()
  await expect(parse({}, 'image.png')).rejects.toThrow()
  await expect(fromFile({ size: 16400, name: 'large.json' } as File)).rejects.toThrow()
})
