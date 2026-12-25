import { ref } from 'vue'
import type { FormalSession } from './accessApi'

// Formal Bearer session stays strictly in page memory; never written to localStorage or sessionStorage.
export const formalSession = ref<FormalSession | null>(null)
export const sessionEpoch = ref(0)
export const sessionNotice = ref('')

export function setFormalSession(next: FormalSession) {
  sessionNotice.value = ''
  formalSession.value = next
  sessionEpoch.value += 1
}

export function clearFormalSession(notice = '') {
  sessionNotice.value = notice
  formalSession.value = null
  sessionEpoch.value += 1
}
