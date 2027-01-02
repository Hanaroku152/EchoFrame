import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import {
  buildReturnLocation,
  formatPlaybackTimestamp,
  freezeMessageVideoContext,
  reconcileDraftVideoContext,
  shouldResetOnEmptyRun,
} from '../src/agent/drawer-handoff.mjs'
import { sessionFixture } from './helpers/session-fixture.mjs'

test('home launcher opens the floating drawer instead of redirecting to Companion', () => {
  const source = fs.readFileSync(new URL('../src/components/agent/AssistantHost.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(source, /router\.push\(\{\s*name:\s*'Companion'\s*\}\)/)
  assert.match(source, /function closeDrawer\(restoreFocus = false\)/)
  assert.match(source, /launcher\.value\?\.focus\(\)/)
  assert.match(source, /function expandToStandalone\(\)/)
  assert.match(source, /assistant\.open = false/)
})

test('freezeMessageVideoContext locks video reference and playback position at send time', () => {
  assert.deepEqual(
    freezeMessageVideoContext({
      videoId: '1001',
      videoTitle: '摄影入门',
      playbackMs: 125000,
      currentPageVideoId: '1001',
    }),
    { videoId: '1001', videoTitle: '摄影入门', playbackMs: 125000 }
  )
  // Stale draft bound to video 1001 while viewing video 2002 must not borrow 2002 playback position.
  assert.deepEqual(
    freezeMessageVideoContext({
      videoId: '1001',
      videoTitle: '摄影入门',
      playbackMs: 42000,
      currentPageVideoId: '2002',
    }),
    { videoId: '1001', videoTitle: '摄影入门', playbackMs: null }
  )
  assert.deepEqual(
    freezeMessageVideoContext({ videoId: '', videoTitle: 'ignored', playbackMs: 10000 }),
    { videoId: '', videoTitle: '', playbackMs: null }
  )
  assert.equal(formatPlaybackTimestamp(125000), '2:05')
  assert.equal(formatPlaybackTimestamp(3600000), '1:00:00')
  assert.equal(formatPlaybackTimestamp(-1), '')
})

test('reconcileDraftVideoContext updates default ref on switch and preserves bound ref for unsent drafts', () => {
  // Empty draft follows navigation to a new video or home page.
  assert.deepEqual(
    reconcileDraftVideoContext({
      currentVideoId: '2002',
      currentVideoTitle: '新视频',
      boundVideoId: '1001',
      boundVideoTitle: '旧视频',
      hasDraftText: false,
    }),
    { videoId: '2002', videoTitle: '新视频', stale: false }
  )
  assert.deepEqual(
    reconcileDraftVideoContext({
      currentVideoId: '',
      currentVideoTitle: '',
      boundVideoId: '2002',
      boundVideoTitle: '新视频',
      hasDraftText: false,
    }),
    { videoId: '', videoTitle: '', stale: false }
  )

  // Non-empty draft keeps its original video ref and flags stale so user can explicitly replace or remove.
  assert.deepEqual(
    reconcileDraftVideoContext({
      currentVideoId: '2002',
      currentVideoTitle: '新视频',
      boundVideoId: '1001',
      boundVideoTitle: '旧视频',
      hasDraftText: true,
    }),
    { videoId: '1001', videoTitle: '旧视频', stale: true }
  )

  // General chat draft without a video ref stays unbound when navigating to a video.
  assert.deepEqual(
    reconcileDraftVideoContext({
      currentVideoId: '2002',
      currentVideoTitle: '新视频',
      boundVideoId: '',
      boundVideoTitle: '',
      hasDraftText: true,
    }),
    { videoId: '', videoTitle: '', stale: false }
  )
})

test('shouldResetOnEmptyRun preserves unsent drafts and in-flight submissions across drawer expand', () => {
  assert.equal(
    shouldResetOnEmptyRun({
      previousRunId: '',
      hasActiveTurn: false,
      hasHistorySession: true,
      mainRoute: false,
      submitting: false,
      managed: true,
      hasDraftText: true,
    }),
    false
  )
  assert.equal(
    shouldResetOnEmptyRun({
      previousRunId: '',
      hasActiveTurn: false,
      hasHistorySession: false,
      mainRoute: false,
      submitting: true,
      managed: true,
      hasDraftText: false,
    }),
    false
  )
  // Explicitly clearing an existing run still resets.
  assert.equal(
    shouldResetOnEmptyRun({
      previousRunId: '11111111-1111-1111-1111-111111111111',
      hasActiveTurn: true,
      hasHistorySession: true,
      mainRoute: false,
      submitting: false,
      managed: true,
      hasDraftText: false,
    }),
    true
  )
})

test('buildReturnLocation restores video playback time or origin path', () => {
  assert.deepEqual(
    buildReturnLocation({ path: '/video/1001', videoId: '1001', playbackMs: 95000, scrollY: 0 }, ''),
    { path: '/video/1001', query: { t: '95' } }
  )
  assert.deepEqual(
    buildReturnLocation({ path: '/video/1001', videoId: '1001', playbackMs: 0, scrollY: 0 }, ''),
    { path: '/video/1001' }
  )
  assert.equal(
    buildReturnLocation({ path: '/search/video?keyword=test', videoId: '', playbackMs: null, scrollY: 320 }, ''),
    '/search/video?keyword=test'
  )
  assert.equal(buildReturnLocation(null, '888'), '/video/888')
  assert.equal(buildReturnLocation(null, ''), '/')
})

test('switching accounts clears draft video reference, return context and selected finding', () => {
  const fixture = sessionFixture()
  try {
    fixture.assistant.draftVideoId = '1001'
    fixture.assistant.draftVideoTitle = '旧视频'
    fixture.assistant.returnTo = { path: '/video/1001', videoId: '1001', playbackMs: 30000, scrollY: 0 }
    fixture.assistant.selectedFinding = { goalId: 'g1', findingId: 'f1' }
    fixture.assistant.runId = '11111111-1111-1111-1111-111111111111'

    fixture.users.login({ userId: 'bob', token: 'bob-token' })

    assert.equal(fixture.assistant.focus, '')
    assert.deepEqual(fixture.assistant.turns, [])
    assert.equal(fixture.assistant.runId, '')
    assert.equal(fixture.assistant.draftVideoId, '')
    assert.equal(fixture.assistant.draftVideoTitle, '')
    assert.equal(fixture.assistant.returnTo, null)
    assert.equal(fixture.assistant.selectedFinding, null)
  } finally {
    fixture.close()
  }
})
