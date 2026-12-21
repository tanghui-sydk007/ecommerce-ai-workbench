import { defineConfigWithVueTs, vueTsConfigs } from '@vue/eslint-config-typescript'
import pluginVue from 'eslint-plugin-vue'

// App.vue composes the features. Only the shell chooses between preview and server data.
const shared = {
  desk: [],
  cases: [],
  collaboration: ['desk/model'],
  facts: ['desk/model'],
  health: [],
  content: ['desk/model', 'facts/review'],
  advice: ['desk/model', 'facts/review', 'facts/OffsetInput.vue', 'facts/imports'],
}

function feature(name) {
  const forbidden = Object.keys(shared).filter(other => other !== name).map(other => `**/${other}/**`)
  const allowed = shared[name].map(path => `!**/${path}`)
  return {
    files: [`src/features/${name}/**/*.{vue,ts}`],
    rules: {
      'no-restricted-imports': ['error', {
        patterns: ['**/App.vue', '**/preview', '**/preview.ts', ...forbidden, ...allowed],
      }],
    },
  }
}

export default defineConfigWithVueTs(
  { files: ['**/*.{vue,ts}'] },
  ...pluginVue.configs['flat/essential'],
  vueTsConfigs.recommended,
  ...Object.keys(shared).map(feature),
)
