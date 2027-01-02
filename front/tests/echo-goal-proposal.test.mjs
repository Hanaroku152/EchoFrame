import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import {
  buildDirectGoalPayload,
  enableGoalSchedule,
  stopScheduledGoal,
  classifyGoalProposal,
  formatGoalReceipt,
  isNativeExpiry,
  needsConsentConfirmation,
} from '../src/agent/echo-goal-proposal.mjs'

test('explicit delegation with unique video produces DIRECT_CREATE payload and receipt', () => {
  const proposal = { action: 'CREATE', video: '1001', objective: '声音太小' }
  const classified = classifyGoalProposal(proposal)
  assert.equal(classified.kind, 'DIRECT_CREATE')
  assert.equal(classified.video, '1001')
  assert.equal(classified.objective, '声音太小')

  const payload = buildDirectGoalPayload({
    video: classified.video,
    objective: classified.objective,
    sessionId: 'sess-1',
    runId: 'run-123',
  })
  assert.deepEqual(payload, {
    video: '1001',
    consent: true,
    sessionId: 'sess-1',
    request: 'run-123',
    objective: '声音太小',
  })

  const receipt = formatGoalReceipt({ video: '1001', title: 'JDK 安装教程', objective: '声音太小' })
  assert.match(receipt, /JDK 安装教程/)
  assert.match(receipt, /1001/)
  assert.match(receipt, /声音太小/)
})

test('ambiguous delegation stays in CLARIFY_VIDEO and never creates directly', () => {
  const missing = classifyGoalProposal({ action: 'CREATE' })
  assert.equal(missing.kind, 'CLARIFY_VIDEO')
  assert.deepEqual(missing.candidates, [])
  assert.equal(buildDirectGoalPayload({ video: missing.video, runId: 'run-1' }), null)

  const multi = classifyGoalProposal({ action: 'CREATE', candidates: ['1001', '1002'], objective: '声音' })
  assert.equal(multi.kind, 'CLARIFY_VIDEO')
  assert.deepEqual(multi.candidates, ['1001', '1002'])
  assert.equal(buildDirectGoalPayload({ video: multi.video, runId: 'run-2' }), null)
})

test('dual-mode VUE_APP_COMPANION branches are removed from router, host and creator nav', () => {
  const routerSrc = fs.readFileSync(new URL('../src/router/index.js', import.meta.url), 'utf8')
  const hostSrc = fs.readFileSync(new URL('../src/components/agent/AssistantHost.vue', import.meta.url), 'utf8')
  const platformSrc = fs.readFileSync(new URL('../src/views/platform/PlatformView.vue', import.meta.url), 'utf8')
  const workspaceSrc = fs.readFileSync(new URL('../src/views/agent/AgentWorkspace.vue', import.meta.url), 'utf8')

  assert.doesNotMatch(routerSrc, /VUE_APP_COMPANION/)
  assert.doesNotMatch(hostSrc, /VUE_APP_COMPANION/)
  assert.doesNotMatch(platformSrc, /VUE_APP_COMPANION/)
  assert.match(routerSrc, /path:\s*'\/platform\/companion'[\s\S]*redirect:/)
  assert.match(routerSrc, /path:\s*'\/agent'[\s\S]*CompanionPage\.vue/)
  assert.match(platformSrc, /to="\/agent"/)
  assert.match(workspaceSrc, /name="goal-draft"/)
  assert.doesNotMatch(workspaceSrc, /v-if="companion && turn\.runId === activeRunId/)
})

test('account-level consent requires first-enable or version change and skips re-signing afterwards', () => {
  assert.equal(needsConsentConfirmation(null), true)
  assert.equal(needsConsentConfirmation({ consented: false, requiredVersion: 'feedback-deepseek-v1' }), true)
  assert.equal(
    needsConsentConfirmation({
      consented: true,
      requiredVersion: 'feedback-deepseek-v2',
      acceptedVersion: 'feedback-deepseek-v1',
    }),
    true
  )
  assert.equal(
    needsConsentConfirmation({
      consented: true,
      requiredVersion: 'feedback-deepseek-v1',
      acceptedVersion: 'feedback-deepseek-v1',
    }),
    false
  )
  assert.equal(isNativeExpiry('9999-12-31 23:59:59.000000'), true)
  assert.equal(isNativeExpiry('2027-02-01 00:00:00.000000'), false)

  const inherited = buildDirectGoalPayload({ video: '1002', runId: 'run-456', consent: false })
  assert.equal(inherited.consent, false)
  assert.equal(inherited.video, '1002')
})

test('direct watch only acknowledges a confirmed timer for the created id', async () => {
  const { signal } = new AbortController()
  const calls = []
  const start = async (...args) => { calls.push(args); return { state: 'ACTIVE' } }
  assert.equal(await enableGoalSchedule('new', signal, start), true)
  assert.equal(await enableGoalSchedule('', signal, start), false)
  assert.deepEqual(calls, [[{ id: 'new', version: 1 }, signal, true]])
  assert.equal(await enableGoalSchedule('new', signal, async () => ({ state: 'OFF' })), false)
  assert.equal(await enableGoalSchedule('new', signal, async () => { throw new Error() }), false)
})

test('pause fences the current timer before updating the business revision', async () => {
  const { signal } = new AbortController()
  const goal = { id: 'a', version: 2 }
  const change = { version: 2, state: 'PAUSED' }
  const calls = []
  const save = async (...args) => calls.push(args)
  await assert.rejects(stopScheduledGoal(goal, change, signal, async () => ({ state: 'ACTIVE' }), save))
  assert.deepEqual(calls, [])
  await stopScheduledGoal(goal, change, signal, async (...args) => {
    calls.push(args)
    return { state: 'OFF' }
  }, save)
  assert.deepEqual(calls, [[goal, signal, false], [change, goal.id, signal]])
})
