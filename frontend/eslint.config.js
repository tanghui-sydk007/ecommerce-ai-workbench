import { defineConfigWithVueTs, vueTsConfigs } from '@vue/eslint-config-typescript'
import pluginVue from 'eslint-plugin-vue'

// App.vue composes the features. Only the shell chooses between preview and server data.
function feature(name, forbidden) {
  return {
    files: [`src/features/${name}/**/*.{vue,ts}`],
    rules: {
      'no-restricted-imports': ['error', {
        patterns: ['**/App.vue', '**/preview', '**/preview.ts', ...forbidden],
      }],
    },
  }
}

export default defineConfigWithVueTs(
  { files: ['**/*.{vue,ts}'] },
  ...pluginVue.configs['flat/essential'],
  vueTsConfigs.recommended,
  feature('desk', ['**/collaboration/**', '**/health/**']),
  feature('collaboration', ['**/health/**', '**/desk/**', '!**/desk/model']),
  feature('health', ['**/desk/**', '**/collaboration/**']),
)
