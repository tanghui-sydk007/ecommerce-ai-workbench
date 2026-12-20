export const probes = ['liveness', 'readiness', 'cache'] as const
export type Probe = (typeof probes)[number]
export type ProbeResult =
  | { state: 'checking' }
  | { state: 'healthy' }
  | { state: 'down'; status: 'DOWN' | 'OUT_OF_SERVICE' }
  | { state: 'unreachable'; reason: 'network' | 'timeout' | 'invalid' }
  | { state: 'unreachable'; reason: 'http'; code: number }

export type Results = Record<Probe, ProbeResult>

export function probePath(probe: Probe) {
  return `/actuator/health/${probe}`
}

export async function checkProbe(probe: Probe): Promise<ProbeResult> {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), 5000)
  try {
    const response = await fetch(probePath(probe), {
      cache: 'no-store',
      signal: controller.signal,
    })
    if (response.status !== 200 && response.status !== 503) {
      return { state: 'unreachable', reason: 'http', code: response.status }
    }
    const body: unknown = await response.json()
    if (body && typeof body === 'object' && 'status' in body) {
      const { status } = body
      if (response.status === 200 && status === 'UP') return { state: 'healthy' }
      if (response.status === 503 && (status === 'DOWN' || status === 'OUT_OF_SERVICE')) {
        return { state: 'down', status }
      }
    }
    return { state: 'unreachable', reason: 'invalid' }
  } catch (error) {
    if (controller.signal.aborted) return { state: 'unreachable', reason: 'timeout' }
    return { state: 'unreachable', reason: error instanceof SyntaxError ? 'invalid' : 'network' }
  } finally {
    clearTimeout(timer)
  }
}

export function summarize(results: Results) {
  if (probes.some((key) => results[key].state === 'checking')) return 'checking'
  if (results.liveness.state === 'unreachable') return 'unknown'
  if (results.liveness.state === 'down') return 'down'
  if (results.readiness.state === 'unreachable') return 'unknown'
  if (results.readiness.state === 'down') return 'notReady'
  if (results.cache.state === 'unreachable') return 'cacheUnknown'
  if (results.cache.state === 'down') return 'degraded'
  return 'ready'
}
