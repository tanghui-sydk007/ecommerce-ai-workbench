import { createApp, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import App from './App.vue'
import { searchTasks, type Actor } from './features/desk/model'
import { previewShops, visibleTasks } from './features/desk/preview'
import { readRoute, recordLink } from './features/desk/navigation'

let app: ReturnType<typeof createApp>

function mount(hash: string, actor: Actor = 'op') {
  history.replaceState(null, '', hash)
  sessionStorage.setItem('demo.actor', actor)
  app = createApp(App)
  app.mount(document.body)
}

async function follow(selector: string) {
  const anchor = document.querySelector<HTMLAnchorElement>(selector)!
  history.pushState(null, '', anchor.href)
  window.dispatchEvent(new HashChangeEvent('hashchange'))
  await nextTick()
}

async function choose(label: string, value: string) {
  const select = document.querySelector<HTMLSelectElement>('select[aria-label="' + label + '"]')!
  select.value = value
  select.dispatchEvent(new Event('change'))
  await nextTick()
}

afterEach(() => {
  app?.unmount()
  document.body.replaceChildren()
  sessionStorage.clear()
  vi.unstubAllGlobals()
})

it('待办、搜索与业务页指向同一记录，从筛选外的记录返回时保留列表', async () => {
  mount('#/inbox?mine=1')
  const original = document.querySelector('.items')!.textContent
  expect(original).not.toContain('35 mm 的桌板能安装吗')
  await follow('.results a[href*="CS-204"]')
  expect(document.querySelector('article')?.textContent).toContain('批次未知')
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('CS-204')
  await follow('.breadcrumb a')
  expect(location.hash).toBe('#/inbox?mine=1')
  expect(document.querySelector('.items')?.textContent).toBe(original)
  await follow('.task[href*="US-103"]')
  const title = document.querySelector('article h2')!.textContent
  expect(document.querySelector('.sources')?.textContent).toContain('新批说明书 B2')
  await follow('nav a[href="#/goods"]')
  await follow('.task[href*="US-103"]')
  expect(document.querySelector('article h2')?.textContent).toBe(title)
  await follow('nav a[href="#/cases"]')
  expect(document.querySelector('.task[href*="US-103"]')).toBeNull()
})

it('客服只看美国站，原文和同款提示均不带出日本站记录', async () => {
  mount('#/goods/US-103', 'cs')
  expect(document.body.textContent).not.toContain('日本站')
  expect(document.querySelector('.counter')?.textContent).toBe('3')
  expect(searchTasks(visibleTasks('cs', 'all'), 'jp')).toEqual([])
  expect(document.querySelector('select[aria-label="店铺范围"]')?.hasAttribute('disabled')).toBe(true)
  await follow('nav a[href="#/settings"]')
  expect(document.querySelector('main')?.textContent).toContain('未接入')
  expect(document.querySelector('main')?.textContent).not.toContain('日本站')
})

it.each(['#/cases/JP-024?from=inbox&actor=op', '#/goods/CS-204', '#/cases/missing'])(
  '错误或无权的链接不会回退到其他详情 %s', (hash) => {
    mount(hash, 'cs')
    expect(document.querySelector('article')).toBeNull()
    expect(document.body.textContent).toContain('无法打开')
    expect(document.body.textContent).not.toContain('45 mm')
  },
)

it('切换演示身份和店铺后清理旧详情，管理员和访客也不显示业务和计数', async () => {
  mount('#/cases/JP-024')
  expect(document.body.textContent).toContain('45 mm')
  await choose('店铺范围', 'us')
  expect(document.body.textContent).not.toContain('45 mm')
  for (const role of ['admin', 'guest']) {
    await choose('切换演示身份', role)
    expect(document.body.textContent).toContain('没有业务权限')
    expect(document.querySelector('article, .counter, .task, .results a')).toBeNull()
  }
})

it('服务状态页保留独立入口，业务演示不向服务端发送请求', async () => {
  const fetch = vi.fn(async () => Response.json({ status: 'UP' }))
  vi.stubGlobal('fetch', fetch)
  mount('#/inbox')
  await follow('nav a[href="#/settings"]')
  expect(fetch).not.toHaveBeenCalled()
  await follow('main a[href="#/health"]')
  expect(fetch).toHaveBeenCalledTimes(3)
  await follow('a.phase')
  expect(document.querySelector('h1')?.textContent).toBe('我的待办')
})

it('样例的处理人可见所属店铺，SKU 查询和规范链接可回到原对象', () => {
  const rows = visibleTasks('op', 'all')
  expect(new Set(rows.map(t => t.id)).size).toBe(rows.length)
  expect(searchTasks(rows, ' cable-01 ')).toEqual(rows)
  for (const task of rows) {
    expect(previewShops[task.owner]).toContain(task.shop)
    expect(readRoute(recordLink(task)).target).toEqual({ workspace: task.workspace, id: task.id })
  }
})
