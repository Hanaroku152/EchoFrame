import test from 'node:test'
import assert from 'node:assert/strict'
import { canExplicitRetryDraft, isStaleDraftUpdate, restoreDraftItems } from '../src/agent/draft-selection.mjs'

test('new drafts require selection, while an uncertain publication keeps its frozen payload selected', () => {
  const draft = { runId: 'run-1', version: 0, state: 'DRAFT', items: [{ id: 'a', playbackMs: 2500 }, { id: 'b', playbackMs: null }] }
  const initial = restoreDraftItems(draft, null, [])
  assert.deepEqual(initial.map(item => item.selected), [false, false])
  assert.equal(initial[0].seconds, 2.5)
  initial[1].selected = true
  assert.deepEqual(restoreDraftItems(draft, draft, initial).map(item => item.selected), [false, true])
  const frozen = { ...draft, state: 'PUBLISHING', items: [draft.items[1]] }
  assert.deepEqual(restoreDraftItems(frozen, draft, initial).map(item => item.selected), [true])
  assert.deepEqual(restoreDraftItems({ ...draft, runId: 'run-2' }, draft, initial).map(item => item.selected), [false, false])
  assert.deepEqual(restoreDraftItems({ ...draft, state: 'CANCELLED', version: 1 }, draft, initial).map(item => item.selected), [false, false])
})

test('stale draft cards cannot overwrite newer versions or progressed states', () => {
  const publishing = { runId: 'run-1', version: 1, state: 'PUBLISHING' }
  assert.equal(isStaleDraftUpdate({ runId: 'run-1', version: 0, state: 'DRAFT' }, publishing), true)
  assert.equal(isStaleDraftUpdate({ runId: 'run-1', version: 1, state: 'DRAFT' }, publishing), true)
  assert.equal(isStaleDraftUpdate({ runId: 'run-1', version: 1, state: 'PUBLISHED' }, publishing), false)
  assert.equal(isStaleDraftUpdate({ runId: 'run-1', version: 2, state: 'PUBLISHING' }, publishing), false)
  assert.equal(isStaleDraftUpdate({ runId: 'run-2', version: 0, state: 'DRAFT' }, publishing), false)
})

test('explicit retry is only enabled after manual receipt check on PUBLISHING without conflict error', () => {
  assert.equal(canExplicitRetryDraft({ state: 'PUBLISHING' }, false, ''), false)
  assert.equal(canExplicitRetryDraft({ state: 'PUBLISHING' }, true, '部分记录已存在'), false)
  assert.equal(canExplicitRetryDraft({ state: 'PUBLISHING' }, true, ''), true)
  assert.equal(canExplicitRetryDraft({ state: 'DRAFT' }, true, ''), false)
  assert.equal(canExplicitRetryDraft({ state: 'PUBLISHED' }, true, ''), false)
  assert.equal(canExplicitRetryDraft({ state: 'CANCELLED' }, true, ''), false)
})
