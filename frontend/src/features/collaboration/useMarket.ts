import { computed, ref, watch, type Ref } from 'vue'
import type { Desk } from './useDesk'
import type { Market, Shop } from '../desk/model'

const preference = 'collaboration.market'

// Session storage holds only a filter. Each server snapshot decides what can appear.
export function useMarket(desk: Ref<Desk | undefined>, shared: boolean, preview: Ref<Market>,
                          previewShops: () => readonly Shop[]) {
  const selected = ref<Market>('all')
  const granted = computed(() => {
    if (!shared) return previewShops()
    const data = desk.value
    const allowed = new Set(data?.tasks.map(t => t.shop))
    if (data?.hasUsCases || data?.productMappings?.includes('L-US')) allowed.add('us')
    if (data?.hasCaseInbox || data?.productMappings?.includes('L-JP')) allowed.add('jp')
    return [...allowed]
  })
  function changeMarket(value: Market) {
    selected.value = value !== 'all' && granted.value.includes(value) ? value : 'all'
    try {
      if (selected.value === 'all') sessionStorage.removeItem(preference)
      else sessionStorage.setItem(preference, selected.value)
    } catch { /* A tab without storage still has a live filter. */ }
  }
  if (shared) watch(desk, (now, old) => {
    if (!now || (old && (old.actor !== now.actor || old.merchant !== now.merchant))) {
      changeMarket('all')
      return
    }
    if (!old) {
      try {
        const stored = sessionStorage.getItem(preference)
        if (stored === 'us' || stored === 'jp') selected.value = stored
      } catch { /* Use the authorized scope. */ }
    }
    if (selected.value !== 'all' && !granted.value.includes(selected.value)) changeMarket('all')
  }, { flush: 'sync' })

  const market = computed<Market>(() => !shared ? preview.value
    : granted.value.length === 1 ? granted.value[0]! : selected.value)
  const showUs = computed(() => !!desk.value?.hasUsCases && market.value !== 'jp')
  const showJapan = computed(() => !!desk.value?.hasCaseInbox && market.value !== 'us')
  return { granted, market, changeMarket, showUs, showJapan }
}
