<script setup lang="ts">
import { ref, watch } from 'vue'
import { offsetInput, stamp } from './review'

defineProps<{ label: string, optional?: boolean }>()
const value = defineModel<string>({ required: true })
const fields = ref(offsetInput(value.value))
watch(value, next => {
  const { local, offset } = fields.value
  if (next !== stamp(local, offset)) fields.value = offsetInput(next)
})
function change() {
  const { local, offset } = fields.value
  value.value = stamp(local, offset)
}
</script>

<template>
  <div class="clock">
    <label>{{ label }}{{ optional ? '（可留空）' : '' }}
      <input v-model="fields.local" type="datetime-local" step="1" :aria-label="label" :required="!optional" @input="change" />
    </label>
    <label>UTC 偏移
      <input v-model="fields.offset" :aria-label="label + '偏移'" required pattern="([+]|-)((0\d|1[0-7]):[0-5]\d|18:00)"
             placeholder="+08:00" maxlength="6" @input="change" />
    </label>
  </div>
</template>
