import { ref, watch } from 'vue'

export function useSearchResults(keyword, search) {
  const results = ref([])
  const loading = ref(false)

  watch(keyword, async (value, _, onCleanup) => {
    results.value = []
    loading.value = !!value
    if (!value) return

    const controller = new AbortController()
    onCleanup(() => controller.abort())
    const { signal } = controller
    try {
      const res = await search(value, signal)
      if (!signal.aborted && res.code === 200) results.value = res.data ?? []
    } catch (error) {
      if (!signal.aborted) console.error('搜索失败', error)
    } finally {
      if (!signal.aborted) loading.value = false
    }
  }, { immediate: true })

  return { results, loading }
}
