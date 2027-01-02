import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import {
  CHECK_OUTCOME_LABELS,
  applyFindingResponse,
  buildChatDeliveries,
  collectFindings,
  findingKey,
  formatSourceCounts,
  isCheckOutcomeFailure,
  isCheckOutcomeIncomplete,
  partitionFindings,
  selectPrimaryCard,
} from '../src/agent/echo-todos.mjs'

test('cross-video todos keep old reminders findable independent of session and read state', () => {
  const goals = Array.from({ length: 8 }, (_, idx) => ({
    id: `g${idx + 1}`,
    version: 1,
    video: String(1000 + idx),
    title: `视频 ${idx + 1}`,
    state: 'ACTIVE',
  }))
  const summaries = new Map()
  // Video 1 has an old reminder from 3 days ago that was already seen in an older session.
  summaries.set('g1', {
    sessionId: 'session-old',
    findings: { audio: '声音太小' },
    inbox: { audio: { title: '声音太小', response: 'OPEN', unread: 0 } },
    deliveries: [{ finding: 'audio', sequence: 1, at: '2026-12-30T10:00:00Z' }],
  })
  // Video 2 has a newer unread finding in the current session.
  summaries.set('g2', {
    sessionId: 'session-current',
    findings: { subtitle: '字幕遮挡画面' },
    inbox: { subtitle: { title: '字幕遮挡画面', response: 'OPEN', unread: 2 } },
    deliveries: [{ finding: 'subtitle', sequence: 2, at: '2027-01-02T09:00:00Z' }],
  })

  const entries = collectFindings(goals, summaries)
  const { pending, handled } = partitionFindings(entries)

  assert.equal(pending.length, 2)
  assert.equal(handled.length, 0)
  // Unread sorts first, while the 3-day-old seen reminder from another session remains in Todos.
  assert.equal(pending[0].key, findingKey('g2', 'subtitle'))
  assert.equal(pending[1].key, findingKey('g1', 'audio'))

  // Primary card shows 1 lead card and rolls the rest into "另有 N 条待办".
  const { lead, remainingCount } = selectPrimaryCard(pending)
  assert.equal(lead.key, findingKey('g2', 'subtitle'))
  assert.equal(remainingCount, 1)
})

test('handling a finding synchronizes Todos and Chat delivery cards by shared finding ID', () => {
  const goals = [{ id: 'g1', version: 2, video: '1001', title: '调音教程', state: 'ACTIVE' }]
  const summaries = new Map([
    [
      'g1',
      {
        sessionId: 'session-main',
        findings: { audio: '声音太小' },
        inbox: { audio: { title: '声音太小', response: 'OPEN', unread: 3 } },
        deliveries: [{ finding: 'audio', sequence: 3, at: '2026-12-30T10:00:00Z' }],
      },
    ],
  ])

  const beforeEntries = collectFindings(goals, summaries)
  assert.equal(partitionFindings(beforeEntries).pending.length, 1)
  const beforeDeliveries = buildChatDeliveries(beforeEntries, 'session-main')
  assert.equal(beforeDeliveries.length, 1)
  assert.equal(beforeDeliveries[0].finding, findingKey('g1', 'audio'))
  assert.equal(beforeDeliveries[0].canReply, true)
  assert.equal(beforeDeliveries[0].handledLabel, '')

  // Record a modification note -> marks finding DONE.
  const updated = applyFindingResponse(summaries, {
    goalId: 'g1',
    findingId: 'audio',
    response: 'DONE',
    note: '下期人声拉高 6dB',
  })
  assert.equal(updated, true)

  const afterEntries = collectFindings(goals, summaries)
  assert.equal(partitionFindings(afterEntries).pending.length, 0)
  assert.equal(partitionFindings(afterEntries).handled.length, 1)

  // Chat delivery card with the same finding ID immediately reflects handled status and disables reply.
  const afterDeliveries = buildChatDeliveries(afterEntries, 'session-main')
  assert.equal(afterDeliveries[0].finding, findingKey('g1', 'audio'))
  assert.equal(afterDeliveries[0].canReply, false)
  assert.equal(afterDeliveries[0].handledLabel, '已处理')
  assert.equal(afterDeliveries[0].note, '下期人声拉高 6dB')

  // Restoring to OPEN brings both Todos and Chat back in sync.
  applyFindingResponse(summaries, { goalId: 'g1', findingId: 'audio', response: 'OPEN' })
  const restoredEntries = collectFindings(goals, summaries)
  assert.equal(partitionFindings(restoredEntries).pending.length, 1)
  assert.equal(buildChatDeliveries(restoredEntries, 'session-main')[0].canReply, true)
})

test('formatSourceCounts reports per-source counts separately without summing', () => {
  assert.equal(formatSourceCounts({ comments: 3, danmaku: 2 }), '评论 3 人 · 弹幕 2 人')
  assert.equal(formatSourceCounts({ comments: 4, danmaku: 0 }), '评论 4 人')
  assert.equal(formatSourceCounts({ comments: 0, danmaku: 5 }), '弹幕 5 人')
  assert.equal(formatSourceCounts({ comments: 0, danmaku: 0 }), '')
})

test('standalone page exposes exactly two primary views (对话 + 待办) and shares Pinia assistant store', () => {
  const page = fs.readFileSync(new URL('../src/views/platform/children/CompanionPage.vue', import.meta.url), 'utf8')
  const dockMatch = page.match(/<nav class="dock"[^>]*>([\s\S]*?)<\/nav>/)
  assert.ok(dockMatch, 'primary dock nav should exist')
  const dockButtons = dockMatch[1].match(/<button\b/g) || []
  assert.equal(dockButtons.length, 2, 'primary navigation should have exactly 2 views')
  assert.match(dockMatch[1], /aria-label="对话"/)
  assert.match(dockMatch[1], /aria-label="待办"/)
  assert.match(page, /class="secondary-menu/)
  assert.match(page, /正在关注/)

  const workspace = fs.readFileSync(new URL('../src/views/agent/AgentWorkspace.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(workspace, /props\.companion\s*\?\s*toRefs\(reactive\(assistantState\(\)\)\)/)
  assert.match(workspace, /storeToRefs\(assistant\)/)
})

test('normal paging, limits, deferrals and format errors are not failures and never claim no issues early', () => {
  for (const outcome of ['MORE', 'AUTO_LIMIT', 'DEFERRED', 'RUNNING', 'FORMAT_ERROR']) {
    assert.equal(isCheckOutcomeIncomplete(outcome), true, `${outcome} must remain incomplete`)
    assert.equal(isCheckOutcomeFailure(outcome), false, `${outcome} must not be misreported as service failure`)
    assert.ok(CHECK_OUTCOME_LABELS[outcome], `${outcome} must have a clear Chinese label`)
  }
  assert.equal(isCheckOutcomeFailure('FAILED'), true)
  assert.equal(isCheckOutcomeIncomplete('FAILED'), true)
  assert.equal(isCheckOutcomeIncomplete('DONE'), false)
  assert.equal(isCheckOutcomeFailure('DONE'), false)
})

test('CompanionFindings renders optional actions, routes to Companion and maps CANCELLED draft state', () => {
  const findings = fs.readFileSync(new URL('../src/views/platform/children/CompanionFindings.vue', import.meta.url), 'utf8')
  assert.match(findings, /v-if="detail\.actions\?\.length"/)
  assert.doesNotMatch(findings, /AgentWorkspace/)
  assert.match(findings, /CANCELLED:\s*'草稿已取消'/)
  const draft = fs.readFileSync(new URL('../src/components/agent/CreatorDraft.vue', import.meta.url), 'utf8')
  assert.match(draft, /取消草稿/)
  assert.match(draft, /确认按原编号重发/)
  assert.match(draft, /回执已确认发送，问题是否改善需结合后续反馈核对/)
})
