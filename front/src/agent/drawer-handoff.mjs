export const MAX_PLAYBACK_MS = 3600000

export function normalizePlaybackMs(value) {
  return Number.isSafeInteger(value) && value >= 0 && value <= MAX_PLAYBACK_MS ? value : null
}

export function formatPlaybackTimestamp(playbackMs) {
  const valid = normalizePlaybackMs(playbackMs)
  if (valid == null) return ''
  const totalSeconds = Math.floor(valid / 1000)
  const hours = Math.floor(totalSeconds / 3600)
  const minutes = Math.floor((totalSeconds % 3600) / 60)
  const seconds = totalSeconds % 60
  const pad = n => String(n).padStart(2, '0')
  return hours > 0 ? `${hours}:${pad(minutes)}:${pad(seconds)}` : `${minutes}:${pad(seconds)}`
}

// Freeze video reference and playback position when a message is submitted.
export function freezeMessageVideoContext({
  videoId = '',
  videoTitle = '',
  playbackMs = null,
  currentPageVideoId = '',
} = {}) {
  const normalizedId = String(videoId || '').trim()
  if (!normalizedId) return { videoId: '', videoTitle: '', playbackMs: null }
  const sameVideo = !currentPageVideoId || String(currentPageVideoId) === normalizedId
  return {
    videoId: normalizedId,
    videoTitle: String(videoTitle || '').trim(),
    playbackMs: sameVideo ? normalizePlaybackMs(playbackMs) : null,
  }
}

// Update default video ref on navigation, while preserving an existing draft's bound video ref.
export function reconcileDraftVideoContext({
  currentVideoId = '',
  currentVideoTitle = '',
  boundVideoId = '',
  boundVideoTitle = '',
  hasDraftText = false,
} = {}) {
  const nextId = String(currentVideoId || '').trim()
  const nextTitle = String(currentVideoTitle || '').trim()
  const prevId = String(boundVideoId || '').trim()
  const prevTitle = String(boundVideoTitle || '').trim()
  if (!hasDraftText) {
    return { videoId: nextId, videoTitle: nextTitle, stale: false }
  }
  if (prevId && prevId !== nextId) {
    return { videoId: prevId, videoTitle: prevTitle, stale: true }
  }
  if (!prevId) {
    return { videoId: '', videoTitle: '', stale: false }
  }
  return { videoId: prevId, videoTitle: nextTitle || prevTitle, stale: false }
}

// Decide whether a route/query change should reset active conversation state.
export function shouldResetOnEmptyRun({
  previousRunId = '',
  hasActiveTurn = false,
  hasHistorySession = false,
  mainRoute = false,
  submitting = false,
  managed = false,
  hasDraftText = false,
} = {}) {
  if (submitting) return false
  if (managed && !previousRunId && hasDraftText && !hasActiveTurn && !mainRoute) return false
  return Boolean(previousRunId || hasActiveTurn || mainRoute || (hasHistorySession && !managed))
}

export function buildReturnLocation(returnTo, fallbackVideoId = '') {
  if (returnTo && typeof returnTo === 'object') {
    if (returnTo.videoId) {
      const ms = normalizePlaybackMs(returnTo.playbackMs)
      const seconds = ms != null ? Math.floor(ms / 1000) : null
      return seconds != null && seconds > 0
        ? { path: `/video/${returnTo.videoId}`, query: { t: String(seconds) } }
        : { path: `/video/${returnTo.videoId}` }
    }
    if (typeof returnTo.path === 'string' && returnTo.path.startsWith('/') && !returnTo.path.startsWith('/agent')) {
      return returnTo.path
    }
  }
  return fallbackVideoId ? `/video/${fallbackVideoId}` : '/'
}
