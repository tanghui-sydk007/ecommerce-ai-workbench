import vue from '@vitejs/plugin-vue'
import { loadEnv } from 'vite'
import { defineConfig } from 'vitest/config'

export default defineConfig(({ mode }) => {
  const { WORKBENCH_API_ORIGIN } = loadEnv(mode, process.cwd(), 'WORKBENCH_API_ORIGIN')
  const apiOrigin = WORKBENCH_API_ORIGIN || 'http://127.0.0.1:18080'

  return {
    plugins: [vue()],
    server: {
      proxy: {
        '/actuator': apiOrigin,
        '/api': apiOrigin,
      },
    },
    test: { environment: 'jsdom' },
  }
})
