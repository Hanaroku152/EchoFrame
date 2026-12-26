// Buttons mounted in the same Vue render share a read, never a write.
const pending = new Map()

export async function loadReaction(request, source, itemId, token, signal) {
  const key = source + ':' + token
  let batch = pending.get(key)
  if (!batch || batch.items.length === 100) {
    batch = { items: [] }
    pending.set(key, batch)
    batch.result = Promise.resolve().then(async () => {
      if (pending.get(key) === batch) pending.delete(key)
      const itemIds = [...new Set(batch.items.filter(item => !item.signal.aborted).map(item => item.id))]
      if (!itemIds.length) return new Map()
      const { data } = await request({
        url: '/feedback/reactions/batch', method: 'POST', authToken: token, data: { source, itemIds },
      })
      return new Map(data.map(state => [String(state.itemId), state]))
    })
  }
  const id = String(itemId)
  batch.items.push({ id, signal })
  const states = await batch.result
  if (!signal.aborted) return states.get(id)
}
