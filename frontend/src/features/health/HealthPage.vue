<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElButton } from 'element-plus/es/components/button/index'
import { checkProbe, probePath, probes, summarize, type Probe, type ProbeResult, type Results } from './health'

const services = {
  liveness: { name: 'Java 服务', healthy: '运行正常', down: '存活检查失败' },
  readiness: { name: '应用就绪', healthy: '已就绪', down: '未就绪' },
  cache: { name: 'Redis 缓存', healthy: '运行正常', down: '已降级' },
}

const summaries = {
  checking: { tone: 'neutral', title: '正在检查服务', hint: '等待健康检查接口返回结果。' },
  ready: { tone: 'good', title: '服务已就绪', hint: 'Java 服务、应用就绪和 Redis 缓存检查均已通过。' },
  unknown: { tone: 'warn', title: '无法确认服务状态', hint: '请检查 Java 服务是否启动、代理地址是否正确，以及接口是否返回有效结果。' },
  down: { tone: 'error', title: 'Java 服务未通过存活检查', hint: '请查看 Java 服务日志，处理启动或运行错误后重试。' },
  notReady: { tone: 'error', title: '应用尚未就绪', hint: '请查看 Java 服务日志，并核对 PostgreSQL 连接。' },
  degraded: { tone: 'warn', title: '应用已就绪，缓存已降级', hint: 'Redis 检查未通过，请检查缓存服务及连接配置。' },
  cacheUnknown: { tone: 'warn', title: '应用已就绪，缓存状态未知', hint: '未获得有效的 Redis 检查结果，请检查缓存接口。' },
}

function label(probe: Probe, result: ProbeResult) {
  switch (result.state) {
    case 'checking': return '检查中'
    case 'healthy': return services[probe].healthy
    case 'down': return services[probe].down
    case 'unreachable':
      if (result.reason === 'http') return `HTTP ${result.code}`
      return { network: '连接失败', timeout: '检查超时', invalid: '响应异常' }[result.reason]
  }
}

const results = reactive<Results>({
  liveness: { state: 'checking' },
  readiness: { state: 'checking' },
  cache: { state: 'checking' },
})
const checkedAt = ref<Date>()
const state = computed(() => summarize(results))
const summary = computed(() => summaries[state.value])
const checking = computed(() => state.value === 'checking')
const dateFormat = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false,
})

async function refresh() {
  await Promise.all(probes.map(async (probe) => {
    results[probe] = { state: 'checking' }
    results[probe] = await checkProbe(probe)
  }))
  checkedAt.value = new Date()
}

onMounted(refresh)
</script>

<template>
  <header>
    <div class="wrap masthead">
      <div class="brand">
        <img src="../../mark.svg?no-inline" alt="" width="36" height="36" />
        <span>AI 运营工作台</span>
      </div>
      <a class="phase" href="#/inbox">返回工作台</a>
    </div>
  </header>

  <main class="wrap">
    <div class="toolbar">
      <div>
        <h1>工程环境</h1>
        <p class="last-check">
          最近检查
          <time v-if="checkedAt" :datetime="checkedAt.toISOString()">{{ dateFormat.format(checkedAt) }}</time>
          <span v-else>等待结果</span>
        </p>
      </div>
      <ElButton
        type="primary"
        class="retry"
        :loading="checking"
        :aria-busy="checking"
        @click="!checking && refresh()"
      >
        <template #icon>
          <svg viewBox="0 0 24 24" aria-hidden="true">
            <path d="M4 11a8 8 0 0 1 14-4l2 2m0-5v5h-5M20 13a8 8 0 0 1-14 4l-2-2m0 5v-5h5" />
          </svg>
        </template>
        {{ checking ? '检查中' : '重新检查' }}
      </ElButton>
    </div>

    <section class="panel" aria-label="服务检查结果">
      <div class="summary" :class="summary.tone" role="status" aria-atomic="true">
        <svg class="indicator" viewBox="0 0 24 24" aria-hidden="true">
          <path v-if="checking" d="M12 6v6l4 2" />
          <path v-else-if="summary.tone === 'good'" d="m5 12 4.5 4.5L19 7" />
          <path v-else d="M12 5v8m0 5v.25" />
        </svg>
        <div>
          <h2>{{ summary.title }}</h2>
          <p>{{ summary.hint }}</p>
        </div>
      </div>
      <ul :aria-busy="checking">
        <li v-for="probe in probes" :key="probe">
          <svg class="service-icon" viewBox="0 0 24 24" aria-hidden="true">
            <g v-if="probe === 'liveness'">
              <rect x="3" y="4" width="18" height="6" rx="1.5" />
              <rect x="3" y="14" width="18" height="6" rx="1.5" />
              <path d="M7 7h.5M7 17h.5" />
            </g>
            <g v-else-if="probe === 'readiness'">
              <ellipse cx="12" cy="5.5" rx="8" ry="3" />
              <path d="M4 5.5v13a8 3 0 0 0 16 0v-13M4 12a8 3 0 0 0 16 0" />
            </g>
            <path v-else d="m12 3 10 5-10 5L2 8ZM2 12l10 5 10-5M2 16l10 5 10-5" />
          </svg>
          <h3>
            {{ services[probe].name }}
            <small v-if="probe === 'readiness'">含 PostgreSQL</small>
          </h3>
          <code>{{ probePath(probe) }}</code>
          <span class="badge" :class="[results[probe].state, probe]">
            {{ label(probe, results[probe]) }}
          </span>
        </li>
      </ul>
    </section>
  </main>
</template>

<style scoped src="./health.css"></style>
