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
    test: {
      environment: 'jsdom',
      coverage: {
        provider: 'v8',
        reporter: ['text', 'json-summary', 'lcov'],
        reportsDirectory: 'coverage',
        include: ['src/**/*.{ts,vue}'],
        exclude: ['src/**/*.spec.ts', 'src/**/*.test.ts', 'src/**/*.d.ts', 'src/main.ts'],
        thresholds: {
          lines: 75,
          statements: 75,
          branches: 75,
          functions: 75,
        },
      },
    },
  }
})
