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

export function buildDirectGoalPayload({ video, objective, sessionId, runId }) {
  const cleanVideo = String(video || '').trim()
  if (!cleanVideo) return null
  const cleanObjective = typeof objective === 'string' ? objective.trim() : ''
  const payload = {
    video: cleanVideo,
    consent: true,
    sessionId: sessionId || null,
    request: runId || (typeof crypto !== 'undefined' && crypto.randomUUID ? crypto.randomUUID() : String(Date.now())),
  }
  if (cleanObjective) payload.objective = cleanObjective
  return payload
}

export function formatGoalReceipt({ video, title, objective }) {
  const target = title ? `《${title}》（视频 ${video}）` : `视频 ${video}`
  const focus = objective ? `，重点关注：${objective}` : ''
  return `已开始关注 ${target}${focus}。`
}
