const STATE_RANK = { DRAFT: 0, PUBLISHING: 1, PUBLISHED: 2, CANCELLED: 2 }

export function isStaleDraftUpdate(next, previous) {
  if (!next || !previous || next.runId !== previous.runId) return false
  const nextVersion = Number(next.version ?? 0)
  const prevVersion = Number(previous.version ?? 0)
  if (nextVersion < prevVersion) return true
  if (nextVersion === prevVersion) {
    const nextRank = STATE_RANK[next.state] ?? -1
    const prevRank = STATE_RANK[previous.state] ?? -1
    if (nextRank < prevRank) return true
  }
  return false
}

export function canExplicitRetryDraft(draft, receiptChecked, conflictError) {
  return draft?.state === 'PUBLISHING' && Boolean(receiptChecked) && !conflictError
}

export function restoreDraftItems(next, previousDraft, previousItems) {
  const selected = new Set(previousItems.filter(item => item.selected).map(item => item.id))
  const sameDraft = previousDraft?.runId === next?.runId
  return (next?.items || []).map(item => ({
    ...item,
    seconds: item.playbackMs == null ? null : item.playbackMs / 1000,
    selected: next?.state === 'PUBLISHING' || next?.state === 'PUBLISHED' || (next?.state === 'DRAFT' && sameDraft && selected.has(item.id)),
  }))
}
