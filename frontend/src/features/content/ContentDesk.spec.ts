import { createApp, h, nextTick, shallowRef } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Task } from '../desk/model'
import { displayKey } from './display'
import ContentDesk from './ContentDesk.vue'
import { CopySession, parseDraft, savedEdit, type Change, type Checklist, type Draft, type Run, type State } from './content'

const original: Task = {
  id: 'US-103', workspace: 'goods', shop: 'us', owner: 'op', kind: '规格差异',
  title: '美店换批', summary: '', due: '', state: '待核对', next: '', sources: [],
}
const at = '2026-12-20T01:05:30Z'
const english: Draft = {
  title: 'Model B cable organizer', feature: 'Available in black.', spec: 'Fits desk thicknesses of 15–35 mm.',
  condition: 'Check the edge profile, underside and clearance.',
}
const japanese: Draft = {
  title: 'デスク用ケーブルホルダー B型', feature: 'カラーはブラックです。', spec: '天板厚15〜35 mmに対応。',
  condition: '天板の縁、裏面の構造、取り付けスペースもご確認ください。',
}
const candidate: Run = {
  id: 'generation', at, status: 'READY',
  draft: { ...english, title: 'Desk cable organizer · Model B', feature: 'Black finish.', spec: 'For desks 15–32 mm thick.' },
}
const readyReport: State['report'] = {
  ruleVersion: 'rules-v1', blocked: false, lines: [
    { field: 'title', status: 'REVIEW', reason: '请复核标题', refs: [] },
    { field: 'feature', status: 'PASS', reason: '颜色未受影响', refs: [] },
    { field: 'spec', status: 'PASS', reason: '厚度一致', refs: [] },
    { field: 'condition', status: 'PASS', reason: '已核安装限制', refs: [] },
  ],
}
const delivery = { id: 'file', name: 'US-v1.txt', at, draftVersion: 1, available: true,
  actorId: 'writer', readers: [] as string[], affectedFields: [], report: readyReport }
function snapshot(overrides: Partial<State> = {}): State {
  return {
    assignmentRevision: 2, mapping: 'L-US', editableShops: ['L-US', 'L-JP'], version: 1, draftVersion: 1, draft: { ...english }, report: readyReport,
    staff: { writer: '林夏', customerService: '陈默' }, savedReport: readyReport,
    confirmed: false, requiresReview: true, canConfirm: true, generationBlock: '', exportReady: overrides.confirmed ?? false,
    runs: [], deliveries: [],
    listings: ['US', 'JP'].map(market => ({ mapping: 'L-' + market, sku: 'CABLE-01', variant: 'B', market })),
    ...overrides,
  }
}
it('保存结果只更新原店原版的基线，保留发出后新写的字，不能清除重新建的编辑', () => {
  const session = new CopySession()
  const local = savedEdit(snapshot())
  session.edits.set('L-US', local)
  local.draft.title = '改稿  '
  const settleSave = session.saving({ mapping: 'L-US', version: 1, operation: 'SAVE',
    requestId: 'one', draft: { ...local.draft }, runId: null })!
  local.draft.title = '又改了一处'
  const saved = snapshot({ version: 2, draftVersion: 2, draft: { ...english, title: '改稿' } })
  settleSave({ ...saved, mapping: 'L-JP' })
  settleSave({ ...saved, version: 3 })
  expect(session.edits.get('L-US')).toBe(local)
  settleSave(saved)
  expect(session.edits.get('L-US')).toMatchObject({ version: 2, base: { title: '改稿' }, draft: { title: '又改了一处' } })
  const replacement = savedEdit(saved)
  session.edits.set('L-US', replacement)
  settleSave(null)
  expect(session.edits.get('L-US')).toBe(replacement)
})

const task = shallowRef(original)
const load = vi.fn<(mapping?: string, change?: Change) => Promise<State | undefined>>()
const download = vi.fn<(mapping: string, id: string, name: string) => Promise<boolean>>()
const checklist = vi.fn<() => Promise<Checklist | undefined>>()
const command = () => load.mock.lastCall![1]!
const find = <T extends HTMLElement = HTMLElement>(selector: string) => document.querySelector<T>(selector)!
const button = (label: string) => [...document.querySelectorAll('button')].find(b => b.textContent.trim() === label)
const click = (label: string) => button(label)!.click()
const textarea = (label: string) => find<HTMLTextAreaElement>('textarea[aria-label="' + label + '"]')
const settle = () => new Promise(resolve => setTimeout(resolve, 0))
let app: ReturnType<typeof createApp>
let mounted = false

beforeEach(() => {
  task.value = original
  Object.assign(HTMLDialogElement.prototype, {
    showModal(this: HTMLDialogElement) { this.open = true },
    close(this: HTMLDialogElement) { this.open = false },
  })
  app = createApp(() => h(ContentDesk, {
    task: task.value, editable: task.value.owner === 'op', busy: false, load, download, checklist,
    onRecheck: () => { task.value = { ...task.value } },
    returnUrl: '#/goods/US-103', reviewUrl: '#/goods/US-103?panel=review',
  }))
})
afterEach(() => {
  if (mounted) app.unmount()
  mounted = false
  document.body.replaceChildren()
  load.mockReset()
  download.mockReset()
  checklist.mockReset()
})

async function mount(data = snapshot()) {
  load.mockResolvedValueOnce(data)
  app.mount(document.body)
  mounted = true
  await settle()
}
async function type(label: string, text: string) {
  const element = textarea(label)
  element.value = text
  element.dispatchEvent(new Event('input'))
  await nextTick()
}
async function switchTo(data: State) {
  load.mockResolvedValueOnce(data)
  const selector = find<HTMLSelectElement>('select[aria-label=文案店铺]')
  selector.value = data.mapping
  selector.dispatchEvent(new Event('change'))
  await settle()
}

it('换批只查已保存稿，返回后未保存的编辑仍在，失权清空清单', async () => {
  const current = { lot: 'LOT-2', value: '[15,32]', unit: 'mm', sourceVersion: 2, evidenceRevision: 4,
    decisionId: 'approval', rowId: 'guide', mapping: 'L-US', attribute: 'thickness' }
  const snapshotData: Checklist = {
    checkedAt: at, shops: [{
      listing: snapshot().listings[0]!, draftVersion: 1,
      supply: { version: 2, lots: ['LOT-2'], from: at, until: null, reason: '实物换批', evidenceId: 'guide', active: true },
      rows: [
        { field: 'spec', text: english.spec, action: 'CHANGE', reason: '核对厚度', saved: [], current: [current] },
        { field: 'feature', text: english.feature, action: 'KEEP', reason: '颜色一致', saved: [], current: [] },
      ],
    }, {
      listing: snapshot().listings[1]!, draftVersion: 0, supply: null,
      rows: [{ field: 'spec', text: '', action: 'NEEDS_EVIDENCE', reason: '待核底稿', saved: [], current: [] }],
    }],
  }
  checklist.mockResolvedValueOnce(snapshotData).mockResolvedValueOnce(snapshotData)
  await mount()
  await type('参数', 'pending changes')
  click('换批清单')
  await settle()
  expect(find('[data-action=CHANGE]').textContent).toContain('15–32 mm')
  expect(find('[data-action=NEEDS_EVIDENCE]').textContent).toContain('待核底稿')
  expect(document.body.textContent).not.toContain('pending changes')
  load.mockResolvedValueOnce(snapshot())
  click('核对本站稿')
  await settle()
  expect(load).toHaveBeenLastCalledWith()
  expect(textarea('参数').value).toBe('pending changes')
  click('换批清单')
  await settle()
  click('重新核对')
  await settle()
  expect(document.body.textContent).not.toContain('15–32 mm')
  expect(find('[role=alert]').textContent).toContain('未读到清单')
})

it('清单撤销原店后顶部返回只读仍获权的店铺，保留本站编辑并丢弃已撤权编辑', async () => {
  const us = snapshot({ listings: snapshot().listings.slice(0, 1) })
  const jp = snapshot({ mapping: 'L-JP', draft: japanese })
  await mount()
  await type('标题', 'US unsaved')
  await switchTo(jp)
  await type('标题', 'JP unsaved')
  const shops = jp.listings.map(listing => ({ listing, supply: null, draftVersion: 1, rows: [] }))
  checklist.mockResolvedValueOnce({ checkedAt: at, shops })
    .mockResolvedValueOnce({ checkedAt: at, shops: shops.slice(0, 1) })
  click('换批清单')
  await settle()
  click('重新核对')
  await settle()
  expect(document.querySelector('[data-shop=L-JP]')).toBeNull()
  const history = find<HTMLAnchorElement>('header a:last-of-type').href
  load.mockResolvedValueOnce(us)
  click('返回文案与交付')
  await settle()
  expect(load).toHaveBeenLastCalledWith()
  expect(history).toContain('mapping=L-US')
  expect(textarea('标题').value).toBe('US unsaved')
  load.mockResolvedValueOnce(snapshot())
  task.value = { ...original }
  await settle()
  await switchTo(jp)
  expect(textarea('标题').value).toBe(japanese.title)
})

it('返回文案前按当前授权读取，不显示已撤权店铺的旧文案或交付详情', async () => {
  const original = snapshot({ mapping: 'L-JP', draft: japanese, deliveries: [delivery] })
  const directory = original.listings.map(listing => ({ listing, missing: 0, match: 0, mismatch: 0, pending: 0 }))
  app.provide(displayKey, async (_: Task, mapping: string) => ({
    mapping, version: 0, coverage: mapping === 'L-JP' ? directory : directory.slice(0, 1),
    items: [], duplicate: false, staff: {},
  }))
  await mount(original)
  click('页面与素材核验')
  await settle()
  find<HTMLButtonElement>('.shops button').click()
  await settle()
  expect(find<HTMLAnchorElement>('header a:last-of-type').href).toContain('mapping=L-US')
  let resolve!: (value: State) => void
  load.mockImplementationOnce(() => new Promise<State>(ok => { resolve = ok }))
  click('返回文案与交付')
  await nextTick()
  expect(document.querySelector('.composition')).toBeNull()
  expect(document.body.textContent).not.toContain(delivery.name)
  resolve(snapshot({ listings: original.listings.slice(0, 1) }))
  await settle()
  expect(textarea('标题').value).toBe(english.title)
  expect(document.body.textContent).not.toContain(delivery.name)
  expect(document.querySelector('option[value="L-JP"]')).toBeNull()
})

it('首稿为空时先生成候选，明确采用和保存后才产生稿件版本', async () => {
  const blank = snapshot({ draftVersion: 0, version: 0, draft: null, report: null })
  await mount(blank)
  expect(find('.composition').textContent).toContain('审定与供货')
  load.mockResolvedValueOnce({ ...blank, version: 1, runs: [candidate] })
  click('生成候选')
  click('生成候选')
  await settle()
  expect(load).toHaveBeenCalledTimes(2)
  expect(command()).toEqual({ requestId: expect.any(String), version: 0, operation: 'GENERATE', mapping: 'L-US', draft: null, runId: null })
  expect(textarea('标题').value).toBe('')
  click('采用全部候选')
  await nextTick()
  expect(textarea('参数').value).toBe(candidate.draft!.spec)
  load.mockResolvedValueOnce(snapshot({ draft: candidate.draft, version: 2 }))
  click('保存并校验')
  await settle()
  expect(command()).toMatchObject({ operation: 'SAVE', version: 1, runId: candidate.id, draft: candidate.draft })
  expect(find('.assessment').textContent).toContain('v1')
})

it('当前店铺未决时点明缺少的依据，禁用生成但保留人工核对', async () => {
  await mount(snapshot({ generationBlock: '美国站厚度未获批准，请核对两份冲突的资料。' }))
  expect(find('.content-desk').textContent).toContain('美国站厚度未获批准')
  expect(button('生成候选')!.disabled).toBe(true)
  expect(button('模拟超时')!.disabled).toBe(true)
  expect(button('粘贴人工稿')!.disabled).toBe(false)
  await switchTo(snapshot({ mapping: 'L-JP' }))
  expect(button('生成候选')!.disabled).toBe(false)
})

it('仅采用参数，保留自写的标题与颜色，重写全部采纳段时去掉候选引用', async () => {
  await mount(snapshot({ runs: [candidate] }))
  await type('标题', 'Model B cable tidy')
  click('采用参数')
  await nextTick()
  expect(textarea('标题').value).toBe('Model B cable tidy')
  expect(textarea('卖点').value).toBe(english.feature)
  expect(textarea('参数').value).toBe(candidate.draft!.spec)
  expect(button('复核此版')!.disabled).toBe(true)
  await type('参数', 'Fits desk thicknesses of 15–32 mm.')
  load.mockResolvedValueOnce(snapshot({ version: 2, draftVersion: 2 }))
  click('保存并校验')
  await settle()
  expect(command().draft).toMatchObject({ spec: 'Fits desk thicknesses of 15–32 mm.', feature: english.feature })
  expect(command().runId).toBeNull()
})

it('日本站粘贴四行人工稿后，切店保留本地修改，不覆盖美国站', async () => {
  await mount()
  const jp = snapshot({ mapping: 'L-JP', version: 0, draftVersion: 0, draft: null, report: null })
  await type('标题', 'US manual')
  await switchTo(jp)
  expect(textarea('标题').value).toBe('')
  click('粘贴人工稿')
  await nextTick()
  await type('人工稿正文', '一行')
  expect(button('填入编辑区')!.disabled).toBe(true)
  await type('人工稿正文', Object.values(japanese).join('\r\n'))
  click('填入编辑区')
  await nextTick()
  expect(textarea('使用限制').value).toBe(japanese.condition)
  await switchTo(snapshot())
  expect(textarea('标题').value).toBe('US manual')
  await switchTo(jp)
  load.mockResolvedValueOnce(snapshot({ mapping: jp.mapping, draft: japanese }))
  click('保存并校验')
  await settle()
  expect(command()).toMatchObject({ mapping: 'L-JP', operation: 'SAVE', version: 0, draft: japanese, runId: null })
  expect(parseDraft('title\n\nspec\ncondition')!.feature).toBe('')
  expect(parseDraft('title\n\nspec\n' + 'a'.repeat(301))).toBeUndefined()
})

it('超时和迟到更新只影响候选，保留未保存稿，迟到候选无采用入口', async () => {
  await mount()
  const timeout: Run = { ...candidate, draft: null, status: 'TIMEOUT' }
  load.mockResolvedValueOnce(snapshot({ version: 2, runs: [timeout] }))
  click('模拟超时')
  await settle()
  await type('标题', 'Manual edit')
  load.mockResolvedValueOnce(snapshot({ version: 3, runs: [{ ...candidate, status: 'LATE' }] }))
  click('模拟迟到')
  await settle()
  expect(command()).toMatchObject({ operation: 'LATE', version: 2, runId: timeout.id, draft: null })
  expect(textarea('标题').value).toBe('Manual edit')
  expect(find('.composition').textContent).toContain('仅供对比')
  expect(button('采用标题')).toBeUndefined()
  expect(button('采用全部候选')).toBeUndefined()
})

it('当厚度变更时定位被阻断句与依据，颜色仍通过，旧文件不可下载', async () => {
  await mount(snapshot({ report: {
    ...readyReport, blocked: true, lines: readyReport.lines.map(line => line.field !== 'spec' ? line : {
      ...line, status: 'BLOCK', reason: '现售范围已变化', refs: [{ mapping: 'L-US', lot: 'LOT-2',
        attribute: 'thickness', decisionId: 'd2', rowId: 'r2', sourceVersion: 2, evidenceRevision: 4, value: '[15,32]', unit: 'mm' }],
    }),
  }, deliveries: [{ ...delivery, available: false }] }))
  expect(find('.assessment [data-field=spec]').dataset.status).toBe('BLOCK')
  expect(find('.assessment [data-field=spec]').textContent).toContain('LOT-2')
  expect(find('.assessment [data-field=feature]').dataset.status).toBe('PASS')
  expect(button('复核此版')!.disabled).toBe(true)
  expect(button('下载文件')).toBeUndefined()
  expect(find('.deliveries').textContent).toContain('US-v1.txt')
})

it('复核绑定目标版本，确认、生成文件和下载须分别操作', async () => {
  await mount()
  click('复核此版')
  expect(find('dialog[open]').textContent).toContain('美国站 · 英语 · v1')
  expect(load).toHaveBeenCalledTimes(1)
  load.mockResolvedValueOnce(snapshot({ version: 2, confirmed: true }))
  click('确认此版')
  click('确认此版')
  await settle()
  expect(command()).toMatchObject({ operation: 'CONFIRM', version: 1, mapping: 'L-US', draft: null, runId: null })
  expect(load).toHaveBeenCalledTimes(2)
  load.mockResolvedValueOnce(snapshot({ version: 3, confirmed: true, deliveries: [delivery] }))
  click('生成本地文件')
  await settle()
  expect(command()).toMatchObject({ operation: 'EXPORT', version: 2 })
  expect(download).not.toHaveBeenCalled()
  expect(find('.deliveries').textContent).toContain('需人工转录')
  load.mockResolvedValueOnce(snapshot({ version: 3, confirmed: true, deliveries: [{ ...delivery, readers: ['customerService'] }] }))
  download.mockResolvedValueOnce(true)
  click('下载文件')
  await settle()
  expect(download).toHaveBeenCalledWith('L-US', delivery.id, delivery.name)
  expect(find('.deliveries').textContent).toContain('服务器已提供给 陈默')
})

it('有文案复核权的同事可复核指定店铺，但不能编辑或代替处理人导出', async () => {
  task.value = { ...original, owner: 'cs' }
  const jp = snapshot({ mapping: 'L-JP', draft: japanese })
  await mount(jp)
  expect(textarea('参数').readOnly).toBe(true)
  expect(button('保存并校验')).toBeUndefined()
  click('复核此版')
  load.mockResolvedValueOnce({ ...jp, version: 2, confirmed: true, exportReady: true })
  click('确认此版')
  await settle()
  expect(command()).toMatchObject({ operation: 'CONFIRM', version: 1, mapping: 'L-JP' })
  expect(button('生成本地文件')).toBeUndefined()
})

it('编辑权不能替代复核权，切到免人工确认的合格稿后才可生成文件', async () => {
  await mount(snapshot({ canConfirm: false }))
  expect(button('复核此版')).toBeUndefined()
  expect(button('生成本地文件')).toBeUndefined()
  expect(find('.assessment').textContent).toContain('等待本站文案复核人确认')
  const report = { ...readyReport, lines: readyReport.lines.map(line => ({ ...line, status: 'PASS' as const })) }
  const direct = snapshot({ mapping: 'L-JP', draft: japanese, canConfirm: false, requiresReview: false,
    report, savedReport: report, exportReady: true })
  await switchTo(direct)
  expect(find('.assessment').textContent).toContain('校验通过')
  expect(button('复核此版')).toBeUndefined()
  load.mockResolvedValueOnce({ ...direct, version: 2, deliveries: [delivery] })
  click('生成本地文件')
  await settle()
  expect(command()).toMatchObject({ operation: 'EXPORT', version: 1, mapping: 'L-JP' })
  expect(button('下载文件')).toBeDefined()
  await type('标题', '新标题')
  expect(button('生成本地文件')!.disabled).toBe(true)
})

it('新版本到达时本地改动先保留并提示冲突，核对前不能覆盖', async () => {
  await mount()
  await type('标题', 'Manual edit')
  load.mockResolvedValueOnce(snapshot({ version: 3, draftVersion: 2, draft: candidate.draft }))
  task.value = { ...original }
  await settle()
  expect(textarea('标题').value).toBe('Manual edit')
  expect(button('保存并校验')!.disabled).toBe(true)
  click('使用最新保存稿')
  await nextTick()
  expect(textarea('标题').value).toBe(candidate.draft!.title)
  expect(find('.composition').textContent).not.toContain('本地未保存')
})

it('在途结果晚于换人和授权变更，不恢复原店铺或旧编辑', async () => {
  await mount()
  let resolve!: (value: State) => void
  load.mockReturnValueOnce(new Promise(done => { resolve = done }))
  await type('标题', '旧店编辑')
  click('生成候选')
  const jp = snapshot({ mapping: 'L-JP', draft: japanese, listings: [snapshot().listings[1]!] })
  load.mockResolvedValueOnce(jp)
  task.value = { ...original, owner: 'cs' }
  await settle()
  resolve(snapshot({ runs: [candidate] }))
  await settle()
  expect(textarea('标题').value).toBe(japanese.title)
  expect(textarea('标题').readOnly).toBe(true)
  expect(find('.content-desk').textContent).not.toContain('美国站')
  expect(button('保存并校验')).toBeUndefined()
})

it('换批后对照原稿和当前依据，标出受影响文件、需通知的人与未收回副本', async () => {
  const reference = { mapping: 'L-US', lot: 'LOT-1', attribute: 'thickness', decisionId: 'd1',
    rowId: 'r1', sourceVersion: 1, evidenceRevision: 2, value: '[15,35]', unit: 'mm' }
  const now = { ...reference, lot: 'LOT-2', decisionId: 'd2', rowId: 'r2', value: '[15,32]' }
  const savedReport = { ...readyReport, lines: readyReport.lines.map(line =>
    line.field === 'spec' ? { ...line, refs: [reference] } : line) }
  const report = { ...readyReport, blocked: true, lines: readyReport.lines.map(line =>
    line.field === 'spec' ? { ...line, status: 'BLOCK' as const, reason: '当前上限为 32 mm', refs: [now] } : line) }
  await mount(snapshot({ savedReport, report, deliveries: [
    { ...delivery, report: savedReport, available: false, affectedFields: ['spec'], readers: ['customerService', 'writer'] },
  ] }))
  const spec = find('.assessment-line[data-field=spec]').textContent
  expect(spec).toContain('保存时 · L-US · LOT-1 · [15,35]')
  expect(spec).toContain('现行 · L-US · LOT-2 · [15,32]')
  expect(spec).toContain('依据变化，需修改')
  expect(find('.assessment-line[data-field=feature]').textContent).toContain('原句保留')
  expect(find('.impact').textContent).toContain('受影响位置 · 参数')
  expect(find('.impact').textContent).toContain('需通知 · 林夏、陈默')
  expect(find('.impact').textContent).toContain('尚未发送通知，已下载的副本无法收回')
  expect(find('header a:last-of-type').getAttribute('href')).toBe('#/goods/US-103?panel=review&mapping=L-US&history=1')
  expect(button('下载文件')).toBeUndefined()
})

it('禁止控制字符，重新核权失败关闭旧确认框并移除稿件', async () => {
  await mount()
  await type('标题', 'Model B\u200b')
  expect(button('保存并校验')!.disabled).toBe(true)
  click('撤销本地修改')
  await nextTick()
  click('复核此版')
  expect(find('dialog[open]')).toBeTruthy()
  load.mockResolvedValueOnce(undefined)
  task.value = { ...original }
  await settle()
  expect(find('dialog, textarea, .deliveries')).toBeNull()
  expect(document.body.textContent).not.toContain(english.title)
})
