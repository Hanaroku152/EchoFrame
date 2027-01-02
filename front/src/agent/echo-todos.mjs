export const RESPONSE_LABELS = Object.freeze({
  DONE: '已处理',
  INACCURATE: '不准确',
  MUTED: '已静音',
})

export const CHECK_OUTCOME_LABELS = Object.freeze({
  AUTO_LIMIT: '自动检查额度已用完，仍可手动检查',
  FAILED: '检查失败，请重试',
  FORMAT_ERROR: '部分反馈未能完成归类，稍后会自动重试',
  RUNNING: '正在检查',
  MORE: '还有反馈待核对',
  DEFERRED: '今天的检查次数已用完，明天继续',
  DONE: '检查完成',
})

// Normal paging (MORE), daily quota (AUTO_LIMIT/DEFERRED), running, and format errors
// must never be misreported as service failures and must never prematurely claim "no issues".
export function isCheckOutcomeIncomplete(outcome) {
  return Boolean(outcome) && outcome !== 'DONE'
}

export function isCheckOutcomeFailure(outcome) {
  return outcome === 'FAILED'
}

export function findingKey(goalId, findingId) {
  return `${goalId}:${findingId}`
}

export function responseLabel(response) {
  return RESPONSE_LABELS[response] || ''
}

// Format per-source counts without summing across sources.
export function formatSourceCounts({ comments = 0, danmaku = 0 } = {}) {
  const parts = []
  if (comments > 0) parts.push(`评论 ${comments} 人`)
  if (danmaku > 0) parts.push(`弹幕 ${danmaku} 人`)
  return parts.join(' · ')
}

export function collectFindings(goals = [], summariesMap = new Map()) {
  const list = []
  for (const goal of goals) {
    const data = summariesMap.get(goal.id)
    if (!data) continue
    const rawFindings = data.findings || {}
    const base = Object.fromEntries(
      Object.entries(rawFindings).map(([id, title]) => [id, { title }])
    )
    const merged = { ...base, ...(data.inbox || {}) }
    for (const [id, item] of Object.entries(merged)) {
      list.push({
        goal,
        data,
        id,
        item,
        key: findingKey(goal.id, id),
      })
    }
  }
  return list
}

// Cross-video pending todos are independent of current session and read state.
export function partitionFindings(entries = [], dismissed = new Set()) {
  const pending = entries
    .filter(e => e.item.response === 'OPEN' || !e.data.inbox)
    .sort((a, b) => Number(!!b.item.unread) - Number(!!a.item.unread))
  const handled = entries.filter(e => e.data.inbox && e.item.response !== 'OPEN')
  const readyFollowups = handled.filter(
    e => !dismissed.has(e.key) && e.item.response === 'DONE' && e.data.followups?.[e.id] === 'READY'
  )
  return { pending, handled, readyFollowups }
}

// Only show one primary lead card in chat; remaining pending items roll into "另有 N 条待办".
export function selectPrimaryCard(pending = [], highlightedKey = '') {
  const lead = pending.find(e => e.key === highlightedKey) || pending[0] || null
  const remainingCount = lead ? Math.max(0, pending.length - 1) : 0
  return { lead, remainingCount }
}

// Build chat timeline delivery rows linked to canonical finding keys so status stays synced.
export function buildChatDeliveries(entries = [], sessionId = '') {
  if (!sessionId) return []
  return entries
    .filter(e => e.data.sessionId === sessionId)
    .flatMap(({ goal, data, id, item, key }) =>
      (data.deliveries || [])
        .filter(d => d.finding === id)
        .map(d => ({
          goal,
          id,
          sequence: d.sequence,
          sessionId: data.sessionId,
          canReply: item.response === 'OPEN' || !data.inbox,
          response: item.response || 'OPEN',
          handledLabel: responseLabel(item.response),
          note: item.note || '',
          delivery: true,
          key: [key, goal.version, d.sequence].join(':'),
          finding: key,
          at: d.at,
          title: item.title,
          video: goal.title,
          unread: item.unread === d.sequence,
        }))
    )
}

// Synchronize a finding's status change in the canonical summaries map (updates both Todos and Chat).
export function applyFindingResponse(summariesMap, { goalId, findingId, response, note } = {}) {
  const summary = summariesMap?.get(goalId)
  if (!summary || !findingId) return false
  if (!summary.inbox) summary.inbox = {}
  const existing = summary.inbox[findingId] || { title: summary.findings?.[findingId] || '' }
  summary.inbox[findingId] = {
    ...existing,
    response,
    unread: response === 'OPEN' ? existing.unread : 0,
    ...(note !== undefined ? { note } : {}),
  }
  return true
}
