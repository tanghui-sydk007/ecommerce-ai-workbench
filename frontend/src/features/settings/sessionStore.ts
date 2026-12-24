import { ref } from 'vue'
import type { FormalSession } from './accessApi'

// Formal Bearer session stays strictly in page memory; never written to localStorage or sessionStorage.
export const formalSession = ref<FormalSession | null>(null)
export const sessionEpoch = ref(0)

export function setFormalSession(next: FormalSession) {
  sessionEpoch.value += 1
  formalSession.value = next
}

export function clearFormalSession() {
  sessionEpoch.value += 1
  formalSession.value = null
}
