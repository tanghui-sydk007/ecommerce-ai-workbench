import { createApp, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import HealthPage from './HealthPage.vue'

function mountPage(request: (url: string) => Promise<Response>) {
  vi.stubGlobal('fetch', request)
  const app = createApp(HealthPage)
  app.mount(document.body)
  return app
}

afterEach(() => {
  vi.unstubAllGlobals()
  document.body.replaceChildren()
})

it('打开页面自动检查，网络中断后可重新检查，同一轮只发一组请求', async () => {
  const requests: string[] = []
  let offline = true
  const app = mountPage(async (url) => {
    requests.push(url)
    if (offline) throw new TypeError('offline')
    return Response.json({ status: 'UP' })
  })
  const button = document.querySelector('button')!
  const summary = document.querySelector('[role=status]')!
  expect(button.disabled).toBe(true)
  await vi.waitFor(() => expect(summary.textContent).toContain('无法确认服务状态'))
  const paths = [
    '/actuator/health/cache',
    '/actuator/health/liveness',
    '/actuator/health/readiness',
  ]
  expect(requests.sort()).toEqual(paths)
  expect(document.querySelectorAll('li')).toHaveLength(3)
  for (const row of document.querySelectorAll('li')) {
    expect(row.textContent).toContain('连接失败')
  }
  expect(document.querySelector('time')?.dateTime).toBeTruthy()
  expect(button.disabled).toBe(false)
  offline = false
  requests.length = 0
  button.click()
  button.click()
  await nextTick()
  expect(button.disabled).toBe(true)
  await vi.waitFor(() => expect(summary.textContent).toContain('服务已就绪'))
  expect(requests.sort()).toEqual(paths)
  expect(document.body.textContent).not.toContain('连接失败')
  expect(button.disabled).toBe(false)
  app.unmount()
})

it.each([
  ['liveness', 503, 'DOWN', 'Java 服务未通过存活检查'],
  ['readiness', 503, 'OUT_OF_SERVICE', '应用尚未就绪'],
  ['cache', 503, 'DOWN', '应用已就绪，缓存已降级'],
  ['cache', 200, 'UNKNOWN', '应用已就绪，缓存状态未知'],
] as const)('仅 %s 返回 %i %s 时给出对应的排查提示', async (probe, code, status, title) => {
  const app = mountPage(async (url) => url === `/actuator/health/${probe}`
    ? Response.json({ status }, { status: code })
    : Response.json({ status: 'UP' }))
  await vi.waitFor(() => {
    expect(document.querySelector('[role=status]')?.textContent).toContain(title)
  })
  app.unmount()
})
