import { defineConfigWithVueTs, vueTsConfigs } from '@vue/eslint-config-typescript'
import pluginVue from 'eslint-plugin-vue'

export default defineConfigWithVueTs(
  { files: ['**/*.{vue,ts}'] },
  ...pluginVue.configs['flat/essential'],
  vueTsConfigs.recommended,
)
