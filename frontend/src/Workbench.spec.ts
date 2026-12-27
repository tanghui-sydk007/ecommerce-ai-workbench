import { createApp, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import App from './App.vue'
import { searchTasks, type Actor } from './features/desk/model'
import { createPreviewScope, previewShops, visibleTasks } from './features/desk/preview'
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
  expect(document.querySelector('.breadcrumb')?.textContent).not.toContain('不在当前列表中')
  const title = document.querySelector('article h2')!.textContent
  expect(document.querySelector('.sources')?.textContent).toContain('新批说明书 B2')
  await follow('nav a[href="#/goods"]')
  await follow('.task[href*="US-103"]')
  expect(document.querySelector('article h2')?.textContent).toBe(title)
  await follow('nav a[href="#/cases"]')
  expect(document.querySelector('.task[href*="US-103"]')).toBeNull()
})

it('跨模块打开列表外记录，刷新仍标明所属模块，返回原筛选', async () => {
  mount('#/goods?mine=1')
  const original = document.querySelector('.items')!.textContent
  await follow('.results a[href*="CS-204"]')
  expect(location.hash).toBe('#/cases/CS-204?from=goods&mine=1')
  function checkDetail() {
    expect(document.title).toBe('问题处理 · AI 运营工作台')
    expect(document.querySelector('.breadcrumb')?.textContent).toContain('问题处理 · CS-204')
    expect(document.querySelector('article')?.textContent).toContain('不在当前列表中')
    expect(document.querySelector('.task[aria-current="true"]')).toBeNull()
    expect(document.querySelector('.items')?.textContent).toBe(original)
  }
  checkDetail()
  app.unmount()
  mount(location.hash)
  checkDetail()
  await follow('.breadcrumb a')
  expect(location.hash).toBe('#/goods?mine=1')
  expect(document.querySelector('.items')?.textContent).toBe(original)
  expect(document.querySelector('article')?.textContent).not.toContain('不在当前列表中')
  expect(document.title).toBe('商品与内容 · AI 运营工作台')
})

it('只切店铺时保留我负责，清除原详情和搜索，切换身份时仍重置', async () => {
  sessionStorage.setItem('demo.market', 'us')
  mount('#/inbox?mine=1', 'qa')
  const input = document.querySelector<HTMLInputElement>('.dialog-head input')!
  input.value = 'CS-204'
  input.dispatchEvent(new Event('input'))
  await nextTick()
  await follow('.results a[href*="CS-204"]')
  await choose('店铺范围', 'jp')
  expect(location.hash).toBe('#/inbox?mine=1')
  expect(input.value).toBe('')
  expect(document.querySelectorAll('.task')).toHaveLength(1)
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-117')
  expect(document.querySelector('.results a[href*="CS-204"]')).toBeNull()
  await choose('切换演示身份', 'op')
  expect(location.hash).toBe('#/inbox')
  expect(document.querySelectorAll('.task')).toHaveLength(5)
})

it('新店没有我负责的事项时保留空列表，主动查看全部才显示其他人的事项', async () => {
  sessionStorage.setItem('demo.market', 'jp')
  mount('#/cases/JP-024?from=cases&mine=1')
  await choose('店铺范围', 'us')
  expect(location.hash).toBe('#/cases?mine=1')
  expect(document.querySelector('.filters [aria-current="true"]')?.textContent).toContain('我负责 0')
  expect(document.querySelector('.items')?.textContent).toContain('暂无匹配事项')
  expect(document.querySelector('article, .task')).toBeNull()
  await follow('.items .empty a')
  expect(location.hash).toBe('#/cases')
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('CS-204')
})

it.each([
  ['guest', 'all', '当前身份没有业务权限'],
  ['op', 'us', '当前范围无法打开这条记录'],
  ['cs', 'jp', '当前范围无法打开这条记录'],
])('缓存页恢复时按当前身份和店铺核对原链接 %s / %s', async (actor, market, message) => {
  const link = '#/cases/JP-024?from=goods&mine=1'
  mount(link)
  expect(document.querySelector('article')?.textContent).toContain('JP-024')
  window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }))
  await nextTick()
  expect(document.querySelector('article, .task, .results a')).toBeNull()
  expect(document.title).toBe('AI 运营工作台')
  sessionStorage.setItem('demo.actor', actor)
  sessionStorage.setItem('demo.market', market)
  window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }))
  await nextTick()
  expect(location.hash).toBe(link)
  expect(document.body.textContent).toContain(message)
  expect(document.querySelector('article, a[href*="JP-024"]')).toBeNull()
  expect(document.body.textContent).not.toContain('45 mm')
  expect(document.title).toBe('AI 运营工作台')
  expect(sessionStorage.getItem('demo.actor')).toBe(actor)
  expect(sessionStorage.getItem('demo.market')).toBe(market)
})

function blockReads() {
  return vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('unavailable', 'SecurityError')
  })
}

async function filterMine() {
  // Chromium emits popstate before hashchange, including for local links.
  history.pushState(null, '', '#/inbox?mine=1')
  window.dispatchEvent(new PopStateEvent('popstate'))
  window.dispatchEvent(new HashChangeEvent('hashchange'))
  await nextTick()
}

it.each([
  ['qa', 'us', 'US-109'],
  ['op', 'jp', 'JP-024'],
  ['cs', 'us', 'CS-204'],
])('存储不可读时继续筛选，保留明确选择的 %s / %s', async (role, shop, code) => {
  const reads = blockReads()
  try {
    mount('#/inbox')
    expect(document.body.textContent).toContain('重新选择')
    await choose('切换演示身份', role)
    if (role !== 'cs') await choose('店铺范围', shop)
    await filterMine()
    expect(document.querySelector<HTMLSelectElement>('.identity select')?.value).toBe(role)
    expect(document.querySelector<HTMLSelectElement>('.context select')?.value).toBe(shop)
    expect(document.querySelectorAll('.task')).toHaveLength(1)
    expect(document.querySelector('.breadcrumb')?.textContent).toContain(code)
  } finally {
    reads.mockRestore()
  }
})

it.each([['qa', 'jp'], ['op', 'us'], ['cs', 'us']])(
  '首次读取失败后恢复可读，同页筛选不能用旧偏好覆盖 %s / %s', async (role, shop) => {
    const reads = blockReads()
    try {
      mount('#/inbox')
      await choose('切换演示身份', role)
      if (role !== 'cs') await choose('店铺范围', shop)
    } finally {
      reads.mockRestore()
    }
    await filterMine()
    expect(document.querySelector<HTMLSelectElement>('.identity select')?.value).toBe(role)
    expect(document.querySelector<HTMLSelectElement>('.context select')?.value).toBe(shop)
    expect(document.querySelectorAll('.task')).toHaveLength(1)
    expect(document.querySelector('.counter')?.textContent).toBe(shop === 'us' ? '3' : '2')
    expect(document.querySelector(shop === 'us' ? 'a[href*="JP-"]' : 'a[href*="US-"], a[href*="CS-"]')).toBeNull()
  },
)

it.each(['reload', 'restore'])('本页选择缺少可核对的存储基准，跨页 %s 后先重新确认', async mode => {
  const reads = blockReads()
  try {
    mount('#/inbox')
    await choose('切换演示身份', 'cs')
    expect(document.querySelectorAll('.task')).toHaveLength(3)
  } finally {
    reads.mockRestore()
  }
  if (mode === 'reload') remount()
  else await restoreCachedPage()
  expect(document.body.textContent).toContain('重新选择')
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  await choose('切换演示身份', 'cs')
  remount()
  expect(document.querySelectorAll('.task')).toHaveLength(3)
  expect(document.querySelector('a[href*="JP-"]')).toBeNull()
})

it('单店偏好丢失后，另一页只恢复旧身份不能解除重新选择', async () => {
  sessionStorage.setItem('demo.market', 'jp')
  mount('#/inbox?mine=1')
  await restoreCachedPage(() => sessionStorage.clear())
  expect(document.body.textContent).toContain('重新选择')
  await restoreCachedPage(() => sessionStorage.setItem('demo.actor', 'op'))
  expect(document.body.textContent).toContain('重新选择')
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  await restoreCachedPage(() => createPreviewScope().save('op', 'jp'))
  expect(location.hash).toBe('#/inbox?mine=1')
  expect(document.querySelectorAll('.task')).toHaveLength(1)
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-024')
  remount()
  expect(document.querySelectorAll('.task')).toHaveLength(1)
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-024')
})

it('读异常只影响跨页确认，已保存的本页单店仍可筛选，恢复可读后可正常重载', async () => {
  mount('#/inbox')
  await choose('店铺范围', 'jp')
  const reads = blockReads()
  try {
    await filterMine()
    expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-024')
  } finally {
    reads.mockRestore()
  }
  remount()
  expect(document.querySelectorAll('.task')).toHaveLength(1)
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-024')
})

async function withFullStorage(action: () => void | Promise<void>) {
  const write = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('full', 'QuotaExceededError')
  })
  try {
    await action()
    expect(write).toHaveBeenCalled()
  } finally {
    write.mockRestore()
  }
}

async function restoreCachedPage(whileAway?: () => void) {
  window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }))
  await nextTick()
  whileAway?.()
  window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }))
  await nextTick()
}

it.each(['guest', 'admin', 'cs'] as const)('保存失败后恢复缓存页不回到旧身份 %s', async role => {
  mount('#/inbox')
  await choose('切换演示身份', 'qa')
  await choose('切换演示身份', 'op')
  await withFullStorage(() => choose('切换演示身份', role))
  expect(document.querySelector<HTMLSelectElement>('[aria-label="切换演示身份"]')?.value).toBe(role)
  expect(document.querySelector('a[href*="JP-"]')).toBeNull()
  if (role === 'cs') expect(document.querySelectorAll('.task')).toHaveLength(3)
  else expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  await restoreCachedPage()
  expect(document.body.textContent).toContain('重新选择')
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()

  await choose('切换演示身份', 'qa')
  app.unmount()
  history.replaceState(null, '', '#/cases/JP-024')
  app = createApp(App)
  app.mount(document.body)
  expect(document.querySelector<HTMLSelectElement>('[aria-label="切换演示身份"]')?.value).toBe('qa')
  expect(document.querySelector('article')?.textContent).toContain('JP-024')
})

it('保存店铺失败后保留本页范围，另一页后来成功切到访客仍生效', async () => {
  mount('#/inbox?mine=1')
  await choose('店铺范围', 'jp')
  await withFullStorage(() => choose('店铺范围', 'us'))
  expect(location.hash).toBe('#/inbox?mine=1')
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('US-103')
  expect(document.querySelector('a[href*="JP-"]')).toBeNull()
  await restoreCachedPage()
  expect(document.body.textContent).toContain('重新选择')
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  await restoreCachedPage(() => createPreviewScope().save('guest', 'all'))
  expect(document.body.textContent).not.toContain('重新选择')
  expect(document.body.textContent).toContain('当前身份没有业务权限')
  expect(document.querySelector('article, .task, .results a')).toBeNull()
})

it.each([['jp', 'us'], ['us', 'jp']] as const)('切店写入失败后，另一页重新保存 %s 仍覆盖本页的 %s', async (saved, local) => {
  mount('#/inbox')
  await choose('店铺范围', saved)
  await withFullStorage(() => choose('店铺范围', local))
  const selected = () => document.querySelector<HTMLSelectElement>('[aria-label="店铺范围"]')!.value
  expect(selected()).toBe(local)
  await restoreCachedPage()
  expect(document.body.textContent).toContain('重新选择')
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  await restoreCachedPage(() => {
    const other = createPreviewScope()
    other.read('open')
    other.save('op', 'all')
    other.save('op', saved)
  })
  expect(selected()).toBe(saved)
  expect(document.querySelector('.breadcrumb')?.textContent).toContain(saved === 'jp' ? 'JP-024' : 'US-103')
  expect(document.querySelector(local === 'jp' ? 'a[href*="JP-"]' : 'a[href*="US-"]')).toBeNull()
})

it('没有存储空间、偏好和导航接口时，请求重选并在明确选择后恢复', async () => {
  vi.stubGlobal('navigation', undefined)
  history.replaceState(null, '', '#/inbox')
  await withFullStorage(() => {
    app = createApp(App)
    app.mount(document.body)
  })
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  expect(document.body.textContent).toContain('重新选择')
  await restoreCachedPage()
  expect(document.body.textContent).toContain('重新选择')
  await choose('切换演示身份', 'op')
  remount()
  expect(document.querySelectorAll('.task')).toHaveLength(5)
})

it.each([['qa', null], [null, 'jp']])('无法预留时，未改变的偏好 %s / %s 不会在后退时变成访客', async (role, shop) => {
  history.replaceState(null, '', '#/cases/JP-024')
  if (role) sessionStorage.setItem('demo.actor', role)
  if (shop) sessionStorage.setItem('demo.market', shop)
  await withFullStorage(() => {
    app = createApp(App)
    app.mount(document.body)
  })
  await restoreCachedPage()
  expect(document.querySelector<HTMLSelectElement>('[aria-label="切换演示身份"]')?.value).toBe(role ?? 'op')
  expect(document.querySelector<HTMLSelectElement>('[aria-label="店铺范围"]')?.value).toBe(shop ?? 'all')
  expect(document.querySelector('article')?.textContent).toContain('JP-024')
})

it('升级前已确认的日店与旧访客偏好并存，即使校验匹配也先重选', async () => {
  // This is the full record produced by the previous preview for op/jp
  // when the last legacy preference was guest/all.
  const id = '1'.repeat(31)
  sessionStorage.setItem('demo.scope', String.fromCharCode(0xe002) + '!' + id)
  sessionStorage.setItem('demo.scope.check', '+' + id + '["guest","all"]')
  sessionStorage.setItem('demo.market', 'all')
  mount('#/cases/JP-024', 'guest')
  expect(document.body.textContent).toContain('重新选择')
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  await choose('切换演示身份', 'op')
  await choose('店铺范围', 'jp')
  remount()
  expect(document.querySelectorAll('.task')).toHaveLength(2)
  expect(document.body.textContent).not.toContain('重新选择')
})

it.each(['restore', 'reload', 'open'])('旧页再次写回相同访客偏好，%s 不得恢复原店详情', async mode => {
  const legacy = (actor: string) => {
    sessionStorage.setItem('demo.actor', actor)
    sessionStorage.setItem('demo.market', 'all')
  }
  legacy('guest')
  mount('#/inbox', 'guest')
  await choose('切换演示身份', 'op')
  await choose('店铺范围', 'jp')
  await follow('.task')
  remount()
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-024')

  const returnToGuest = () => {
    legacy('qa')
    legacy('guest')
  }
  if (mode === 'restore') await restoreCachedPage(returnToGuest)
  else {
    returnToGuest()
    if (mode === 'open') history.replaceState(null, '', location.href)
    remount()
  }
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  expect(document.title).toBe('AI 运营工作台')
  remount()
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  await choose('切换演示身份', 'op')
  await choose('店铺范围', 'us')
  remount()
  expect(document.querySelectorAll('.task')).toHaveLength(3)
  expect(document.querySelector('a[href*="JP-"]')).toBeNull()
})

it.each(['guest', 'cs', 'us'])('已存日店后旧页面改选 %s，返回和重载不显示旧日店', async choice => {
  mount('#/inbox?mine=1')
  await choose('店铺范围', 'jp')
  await follow('.task')
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-024')
  await restoreCachedPage(() => {
    sessionStorage.setItem('demo.actor', choice === 'us' ? 'op' : choice)
    sessionStorage.setItem('demo.market', choice === 'guest' ? 'all' : 'us')
  })
  for (const reload of [false, true]) {
    if (reload) remount()
    expect(document.querySelector('article, a[href*="JP-"]')).toBeNull()
    expect(document.title).toBe('AI 运营工作台')
    expect(document.body.textContent).toMatch(/重新选择|没有业务权限|当前范围无法打开/)
  }
  await choose('切换演示身份', 'qa')
  await choose('店铺范围', 'jp')
  remount()
  expect(document.querySelectorAll('.task')).toHaveLength(2)
  expect(document.body.textContent).not.toContain('重新选择')
})

it.each([false, true])('没有导航接口，另一页切访客写失败后旧日店失效，预置旧记录 %s', async legacy => {
  vi.stubGlobal('navigation', undefined)
  if (legacy) sessionStorage.setItem('demo.scope', 'op:jp    ')
  mount('#/inbox?mine=1')
  if (!legacy) await choose('店铺范围', 'jp')
  await follow('.task')
  await restoreCachedPage()
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-024')
  await withFullStorage(() => restoreCachedPage(() => {
    const other = createPreviewScope()
    expect(other.read('open')).toEqual(['op', 'jp'])
    other.save('guest', 'all')
  }))
  for (const reload of [false, true]) {
    if (reload) remount()
    expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
    expect(document.body.textContent).toContain('重新选择')
    expect(document.title).toBe('AI 运营工作台')
  }
  await choose('切换演示身份', 'op')
  await choose('店铺范围', 'jp')
  remount()
  expect(document.querySelectorAll('.task')).toHaveLength(2)
})

it('缺少导航接口且两页先后保存失败，本页临时店铺不能盖过另一页切访客', async () => {
  vi.stubGlobal('navigation', undefined)
  mount('#/inbox')
  await choose('店铺范围', 'jp')
  await withFullStorage(() => choose('店铺范围', 'all'))
  expect(document.querySelectorAll('.task')).toHaveLength(5)
  await withFullStorage(() => restoreCachedPage(() => {
    const other = createPreviewScope()
    expect(other.read('open')).toEqual(['guest', 'all'])
    expect(other.reselect.value).toBe(true)
    other.save('guest', 'all')
  }))
  for (const reload of [false, true]) {
    if (reload) remount()
    expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
    expect(document.body.textContent).toContain('重新选择')
  }
})

it.each([['店铺范围', 'us'], ['切换演示身份', 'cs']])(
  '仅主记录写失败时本页可用，换页后持续重选 %s', async (label, value) => {
    mount('#/inbox?mine=1')
    await choose('店铺范围', 'jp')
    const setItem = Storage.prototype.setItem
    const write = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, key, value) {
      if (key === 'demo.scope') throw new DOMException('full', 'QuotaExceededError')
      setItem.call(this, key, value)
    })
    try {
      await choose(label, value)
    } finally {
      write.mockRestore()
    }
    expect(document.querySelectorAll('.task')).toHaveLength(value === 'cs' ? 3 : 1)
    expect(document.querySelector('a[href*="JP-"]')).toBeNull()
    const other = createPreviewScope()
    expect(other.read('open')).toEqual(['guest', 'all'])
    expect(other.reselect.value).toBe(true)
    await restoreCachedPage()
    expect(document.body.textContent).toContain('重新选择')
    expect(document.querySelector('article, .task')).toBeNull()
  },
)

it.each(['cs', 'qa'] as const)('读取异常时选择 %s，其他文档不能凭恢复可读回到全部店铺', async role => {
  const reads = blockReads()
  try {
    mount('#/inbox')
    await choose('切换演示身份', role)
    if (role === 'qa') await choose('店铺范围', 'us')
    expect(document.querySelectorAll('.task')).toHaveLength(3)
  } finally {
    reads.mockRestore()
  }
  const other = createPreviewScope()
  expect(other.read('open')).toEqual(['guest', 'all'])
  expect(other.reselect.value).toBe(true)
  other.save('cs', 'us')
  expect(createPreviewScope().read('open')).toEqual(['cs', 'us'])
})

it.each(['op', 'cs'] as const)('满额双旧偏好改选 %s 美店，刷新和另一页均采用本次保存', async role => {
  vi.stubGlobal('navigation', undefined)
  sessionStorage.setItem('demo.actor', 'op')
  sessionStorage.setItem('demo.market', 'jp')
  const original = Storage.prototype.setItem
  const limit = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, key, value) {
    if (value.length > (this.getItem(key)?.length ?? 0)) throw new DOMException('full', 'QuotaExceededError')
    original.call(this, key, value)
  })
  try {
    mount('#/inbox')
    await choose(role === 'op' ? '店铺范围' : '切换演示身份', role === 'op' ? 'us' : role)
    remount()
    expect(document.querySelectorAll('.task')).toHaveLength(3)
    expect(createPreviewScope().read('open')).toEqual([role, 'us'])
    expect(document.querySelector('a[href*="JP-"]')).toBeNull()
  } finally {
    limit.mockRestore()
  }
  await restoreCachedPage(() => sessionStorage.setItem('demo.actor', 'guest'))
  expect(document.querySelector('article, .task, .counter')).toBeNull()
})

it('无导航接口且首次读取失败，另一页确认客服后旧页不撤销保存', async () => {
  vi.stubGlobal('navigation', undefined)
  const reads = blockReads()
  try {
    mount('#/inbox')
    expect(document.body.textContent).toContain('重新选择')
  } finally {
    reads.mockRestore()
  }
  const other = createPreviewScope()
  await restoreCachedPage(() => {
    other.read('open')
    other.save('cs', 'us')
    expect(createPreviewScope().read('open')).toEqual(['cs', 'us'])
    other.suspend()
  })
  expect(document.querySelectorAll('.task')).toHaveLength(3)
  expect(other.read('restore')).toEqual(['cs', 'us'])
  remount()
  expect(document.querySelectorAll('.task')).toHaveLength(3)
  expect(document.querySelector('a[href*="JP-"]')).toBeNull()
})

it.each(['reload', 'restore'])('强制回填更早的一整份偏好，%s 不能把记录变化当成重选', async mode => {
  vi.stubGlobal('navigation', undefined)
  mount('#/inbox')
  await choose('店铺范围', 'jp')
  const older = Object.entries(sessionStorage)
  await choose('切换演示身份', 'cs')
  await restoreCachedPage(() => sessionStorage.clear())
  expect(document.body.textContent).toContain('重新选择')
  const replay = () => {
    sessionStorage.clear()
    for (const [key, value] of older) sessionStorage.setItem(key, value)
  }
  if (mode === 'reload') {
    replay()
    remount()
  } else await restoreCachedPage(replay)
  expect(document.body.textContent).toContain('重新选择')
  expect(document.querySelector('article, .task, .counter')).toBeNull()
  await restoreCachedPage(() => createPreviewScope().save('cs', 'us'))
  expect(document.querySelectorAll('.task')).toHaveLength(3)
})

it('待重选期间原样恢复上次保存的记录和校验信息仍需用户确认', async () => {
  mount('#/inbox')
  await choose('店铺范围', 'jp')
  const original = Object.entries(sessionStorage)
  await restoreCachedPage(() => sessionStorage.clear())
  expect(document.body.textContent).toContain('重新选择')
  await restoreCachedPage(() => {
    for (const [key, value] of original) sessionStorage.setItem(key, value)
  })
  expect(document.body.textContent).toContain('重新选择')
  expect(document.querySelector('article, .task')).toBeNull()
  remount()
  expect(document.body.textContent).toContain('重新选择')
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  await choose('切换演示身份', 'cs')
  expect(document.querySelectorAll('.task')).toHaveLength(3)
})

it.each(['op:jp    ', 'qa:us    '])('待重选时重新读到旧记录 %s 不能充当用户确认', async legacy => {
  mount('#/inbox')
  await choose('店铺范围', 'us')
  await restoreCachedPage(() => sessionStorage.clear())
  expect(document.body.textContent).toContain('重新选择')
  await restoreCachedPage(() => {
    sessionStorage.clear()
    sessionStorage.setItem('demo.scope', legacy)
  })
  expect(document.body.textContent).toContain('重新选择')
  expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
  await choose('切换演示身份', 'cs')
  remount()
  expect(document.querySelectorAll('.task')).toHaveLength(3)
})

it('范围缺失后重新打开另一页仍需明确重选，旧字段不会解除提示', async () => {
  mount('#/inbox')
  await choose('店铺范围', 'jp')
  await restoreCachedPage(() => sessionStorage.clear())
  expect(document.body.textContent).toContain('重新选择')
  for (const legacy of [false, true]) {
    if (legacy) sessionStorage.setItem('demo.actor', 'op')
    const other = createPreviewScope()
    expect(other.read('open')).toEqual(['guest', 'all'])
    expect(other.reselect.value).toBe(true)
  }
  await choose('切换演示身份', 'cs')
  expect(createPreviewScope().read('open')).toEqual(['cs', 'us'])
})

it.each(['guest', 'failed', 'keep'])('旧紧凑单店记录跨文档改选后核实最新选择 %s', async action => {
  vi.stubGlobal('navigation', undefined)
  sessionStorage.setItem('demo.scope', String.fromCharCode(0xe002, 1))
  mount('#/cases/JP-024')
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-024')
  if (action === 'guest') {
    sessionStorage.setItem('demo.actor', 'guest')
    sessionStorage.setItem('demo.market', 'all')
  } else if (action === 'failed') {
    const other = createPreviewScope()
    expect(other.read('open')).toEqual(['op', 'jp'])
    await withFullStorage(() => other.save('guest', 'all'))
    other.suspend()
  }
  const fresh = createPreviewScope()
  expect(fresh.read('open')).toEqual(action === 'keep' ? ['op', 'jp'] : ['guest', 'all'])
  expect(fresh.reselect.value).toBe(action !== 'keep')
})

it('写入失败后刷新本页仍保持受限，其他文档成功保存后再按保存值恢复', async () => {
  mount('#/inbox')
  await choose('店铺范围', 'jp')
  await withFullStorage(() => choose('切换演示身份', 'guest'))
  app.unmount()
  app = createApp(App)
  app.mount(document.body)
  expect(document.querySelector('article, .task, .results a')).toBeNull()
  await restoreCachedPage(() => createPreviewScope().save('op', 'jp'))
  expect(document.querySelector('article')?.textContent).toContain('JP-024')
})

it('旧版定长偏好遇到写失败时也需要明确重选，之后同步成功保存的选择', async () => {
  sessionStorage.setItem('demo.scope', 'op:jp    ')
  mount('#/inbox')
  expect(document.querySelectorAll('.task')).toHaveLength(2)
  await withFullStorage(() => choose('店铺范围', 'us'))
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('US-103')
  await restoreCachedPage(() => {
    const other = createPreviewScope()
    expect(other.read('open')).toEqual(['guest', 'all'])
    expect(other.reselect.value).toBe(true)
  })
  expect(document.body.textContent).toContain('重新选择')
  await restoreCachedPage(() => createPreviewScope().save('op', 'jp'))
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-024')
})

it.each([false, true])('写入失败后缺少原偏好，刷新仍拒绝旧内容，先从缓存恢复 %s', async restored => {
  sessionStorage.setItem('demo.market', 'jp')
  mount('#/inbox')
  await withFullStorage(() => choose('切换演示身份', 'guest'))
  sessionStorage.removeItem('demo.market')
  if (restored) await restoreCachedPage()
  app.unmount()
  app = createApp(App)
  app.mount(document.body)
  expect(document.querySelector('article, .task, .results a')).toBeNull()
  await restoreCachedPage(() => createPreviewScope().save('op', 'jp'))
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('JP-024')
})

it('有预留记录后清空偏好不能当成从未预留', async () => {
  history.replaceState(null, '', '#/cases/JP-024')
  app = createApp(App)
  app.mount(document.body)
  expect(document.querySelector('article')).not.toBeNull()
  await restoreCachedPage(() => sessionStorage.clear())
  expect(document.querySelector('article, .task, .results a')).toBeNull()
})

function remount() {
  app.unmount()
  app = createApp(App)
  app.mount(document.body)
}

it.each(['us', 'jp'] as const)('写失败后另一页删除再保存 %s，页面重建不恢复旧的全部店铺', async shop => {
  mount('#/inbox')
  await choose('店铺范围', shop)
  await withFullStorage(() => choose('店铺范围', 'all'))
  expect(document.querySelectorAll('.task')).toHaveLength(5)
  sessionStorage.clear()
  createPreviewScope().save('op', shop)
  remount()
  expect(document.querySelector<HTMLSelectElement>('[aria-label="店铺范围"]')?.value).toBe(shop)
  expect(document.querySelectorAll('.task')).toHaveLength(shop === 'us' ? 3 : 2)
})

it.each(['guest', 'cs', 'us'] as const)('保存的受限范围 %s 丢失后，重载先提示重新选择', async choice => {
  mount('#/inbox')
  await choose(choice === 'us' ? '店铺范围' : '切换演示身份', choice)
  sessionStorage.clear()
  for (let i = 0; i < 2; i++) {
    remount()
    expect(document.querySelector('article, .task, .counter, .results a')).toBeNull()
    expect(document.body.textContent).toContain('重新选择')
  }
  await choose('切换演示身份', 'op')
  remount()
  expect(document.body.textContent).not.toContain('重新选择')
  expect(document.querySelectorAll('.task')).toHaveLength(5)
})

it('同址后退只触发 popstate 时，刷新仍使用本页未保存的访客身份', async () => {
  mount('#/inbox')
  const previous = history.state
  history.pushState(null, '', location.href)
  await withFullStorage(() => choose('切换演示身份', 'guest'))
  history.replaceState(previous, '', location.href)
  window.dispatchEvent(new PopStateEvent('popstate', { state: previous }))
  remount()
  expect(document.querySelector('article, .task, .results a')).toBeNull()
})

it('只有旧版店铺偏好时，丢失店铺再刷新不能回到全部店铺', () => {
  sessionStorage.setItem('demo.market', 'us')
  history.replaceState(null, '', '#/cases/JP-024')
  app = createApp(App)
  app.mount(document.body)
  expect(document.body.textContent).toContain('当前范围无法打开')
  sessionStorage.removeItem('demo.market')
  remount()
  expect(document.querySelector('article, a[href*="JP-"]')).toBeNull()
  expect(document.body.textContent).toContain('重新选择')
})

it('首次打开时无法预留空间也保留原来的受限身份', async () => {
  sessionStorage.setItem('demo.actor', 'guest')
  await withFullStorage(() => {
    history.replaceState(null, '', '#/cases/JP-024')
    app = createApp(App)
    app.mount(document.body)
  })
  expect(document.body.textContent).toContain('当前身份没有业务权限')
  expect(document.querySelector('article, .task, .results a')).toBeNull()
})

it('首访前已满时保留完整的有权偏好，其他文档随后切到访客也能收窄', async () => {
  sessionStorage.setItem('demo.actor', 'op')
  sessionStorage.setItem('demo.market', 'jp')
  await withFullStorage(() => {
    history.replaceState(null, '', '#/cases/JP-024')
    app = createApp(App)
    app.mount(document.body)
  })
  await restoreCachedPage()
  expect(document.querySelector('article')?.textContent).toContain('JP-024')
  expect(document.querySelector('a[href*="US-103"]')).toBeNull()
  await restoreCachedPage(() => createPreviewScope().save('guest', 'all'))
  expect(document.querySelector('article, .task, .results a')).toBeNull()
  expect(document.title).toBe('AI 运营工作台')
})

it('旧缓存页已无法确认当前范围时不恢复旧详情', async () => {
  mount('#/cases/JP-024')
  expect(document.querySelector('article')).not.toBeNull()
  await restoreCachedPage(() => sessionStorage.clear())
  expect(document.querySelector('article, .task, .results a')).toBeNull()
  expect(document.title).toBe('AI 运营工作台')
})

it('恢复可见范围后仍能从原详情返回筛选列表', async () => {
  mount('#/cases/JP-024?from=goods&mine=1', 'guest')
  expect(document.querySelector('article')).toBeNull()
  window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }))
  await nextTick()
  sessionStorage.setItem('demo.actor', 'op')
  sessionStorage.setItem('demo.market', 'jp')
  window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }))
  await nextTick()
  expect(document.querySelector('.breadcrumb')?.textContent).toContain('问题处理 · JP-024')
  expect(document.title).toBe('问题处理 · AI 运营工作台')
  expect(document.querySelectorAll('.task')).toHaveLength(0)
  await follow('.breadcrumb a')
  expect(location.hash).toBe('#/goods?mine=1')
  expect(document.querySelector('.filters [aria-current=true]')?.textContent).toBe('我负责 0')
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
    expect(document.title).toBe('AI 运营工作台')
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
