import { afterEach, expect, it, vi } from 'vitest'
import { checkProbe } from './health'

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it.each(['DOWN', 'OUT_OF_SERVICE'])('识别 503 和 %s 组成的失败结果', async (status) => {
  vi.stubGlobal('fetch', async () => Response.json({ status }, { status: 503 }))
  expect(await checkProbe('readiness')).toEqual({ state: 'down', status })
})

it.each([
  [200, '<html>Login</html>'],
  [200, 'null'],
  [200, '{"status":"DOWN"}'],
  [200, '{"status":"UNKNOWN"}'],
  [503, '{"status":"UP"}'],
  [503, '{}'],
])('HTTP %i 返回 %s 时无法确认服务状态', async (status, body) => {
  vi.stubGlobal('fetch', async () => new Response(body, { status }))
  expect(await checkProbe('liveness')).toEqual({ state: 'unreachable', reason: 'invalid' })
})

it('保留代理错误的 HTTP 状态码，不信任错误页内的健康状态', async () => {
  vi.stubGlobal('fetch', async () => Response.json({ status: 'UP' }, { status: 502 }))
  expect(await checkProbe('cache')).toEqual({ state: 'unreachable', reason: 'http', code: 502 })
})

it('请求超时会中止连接，允许下一轮重新检查', async () => {
  vi.useFakeTimers()
  const stalled = (_url: string, { signal }: RequestInit) =>
    new Promise((_, reject) => signal?.addEventListener('abort', () => reject(signal.reason)))
  vi.stubGlobal('fetch', stalled)
  const result = checkProbe('liveness')
  await vi.advanceTimersByTimeAsync(5000)
  expect(await result).toEqual({ state: 'unreachable', reason: 'timeout' })
  vi.stubGlobal('fetch', async () => Response.json({ status: 'UP' }))
  expect(await checkProbe('liveness')).toEqual({ state: 'healthy' })
})
