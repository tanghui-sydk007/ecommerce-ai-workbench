<script setup lang="ts">
import { ref } from 'vue'

defineProps<{ busy: boolean, notice: string }>()
const emit = defineEmits<{ enter: [code: string] }>()
const code = ref('')
function enter() {
  emit('enter', code.value)
  code.value = ''
}
</script>

<template>
  <main class="login">
    <form autocomplete="off" @submit.prevent="enter">
      <header><img src="../../mark.svg" alt="" width="32" height="32" />AI 运营工作台</header>
      <h1>本机协作演示</h1>
      <p>使用启动终端中对应账号的临时口令。本页仅处理合成资料，不会发布或发送消息。</p>
      <label>临时口令
        <input v-model="code" type="password" autocomplete="off" required autofocus :disabled="busy" />
      </label>
      <p v-if="notice" role="alert">{{ notice }}</p>
      <button :disabled="busy || !code.trim()">{{ busy ? '正在连接…' : '进入工作台' }}</button>
      <small>口令仅在本标签页暂存。切换账号前请退出。</small>
    </form>
  </main>
</template>

<style scoped>
.login { min-height: 100dvh; display: grid; place-items: center; padding: 16px; }
form { display: grid; gap: 18px; width: min(410px, 100%); padding: clamp(24px, 5vw, 38px); background: white; border-radius: 18px; border: 1px solid var(--line); }
header { display: flex; align-items: center; gap: 10px; font-weight: 600; font-size: 16px; }
h1 { font-size: 24px; margin: 12px 0 -8px; }
p, small { color: var(--secondary); }
input, button { font: inherit; border-radius: 8px; padding: 12px; }
input { width: 100%; margin-top: 8px; border: 1px solid #adbfbe; outline-color: var(--brand); }
button { background: var(--brand); color: white; border: 0; cursor: pointer; font-weight: 600; }
button:disabled { opacity: .6; cursor: default; }
[role="alert"] { color: #9d3416; }
</style>
