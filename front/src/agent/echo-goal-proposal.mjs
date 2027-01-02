export function classifyGoalProposal(proposal) {
  if (!proposal || typeof proposal !== 'object') return { kind: 'UNKNOWN' }
  const action = String(proposal.action || '')
  const video = proposal.video ? String(proposal.video).trim() : ''
  const objective = typeof proposal.objective === 'string' ? proposal.objective.trim() : ''
  const candidates = Array.isArray(proposal.candidates)
    ? proposal.candidates.map(v => String(v || '').trim()).filter(Boolean)
    : []

  if (action === 'CREATE') {
    if (video) return { kind: 'DIRECT_CREATE', action, video, objective, candidates: [] }
    return { kind: 'CLARIFY_VIDEO', action, video: '', objective, candidates }
  }
  if (action === 'LIST') return { kind: 'LIST', action, video, objective, candidates: [] }
  return { kind: 'MANAGE', action, video, objective, candidates }
}

export function buildDirectGoalPayload({ video, objective, sessionId, runId, consent = true }) {
  const cleanVideo = String(video || '').trim()
  if (!cleanVideo) return null
  const cleanObjective = typeof objective === 'string' ? objective.trim() : ''
  const payload = {
    video: cleanVideo,
    consent: Boolean(consent),
    sessionId: sessionId || null,
    request: runId || (typeof crypto !== 'undefined' && crypto.randomUUID ? crypto.randomUUID() : String(Date.now())),
  }
  if (cleanObjective) payload.objective = cleanObjective
  return payload
}

export function isNativeExpiry(expiresUtc) {
  return typeof expiresUtc === 'string' && expiresUtc.startsWith('9999-')
}

export function needsConsentConfirmation(status) {
  if (!status || typeof status !== 'object') return true
  if (!status.consented) return true
  if (status.requiredVersion && status.acceptedVersion && status.requiredVersion !== status.acceptedVersion) {
    return true
  }
  return false
}

export function formatGoalReceipt({ video, title, objective }) {
  const target = title ? `《${title}》（视频 ${video}）` : `视频 ${video}`
  const focus = objective ? `，重点关注：${objective}` : ''
  return `已开始关注 ${target}${focus}。`
}

export async function enableGoalSchedule(id, signal, schedule) {
  if (!id || signal.aborted) return false
  try {
    // Only the original creation revision may start a timer on request replay.
    return (await schedule({ id, version: 1 }, signal, true)).state === 'ACTIVE'
  } catch {
    return false
  }
}

export async function stopScheduledGoal(goal, change, signal, schedule, save) {
  // The timer owns the active lease. Fence it before changing the business revision.
  const { state } = await schedule(goal, signal, false)
  if (!['OFF', 'DISABLED'].includes(state) || signal.aborted) throw new Error('Stop not confirmed')
  return save(change, goal.id, signal)
}
