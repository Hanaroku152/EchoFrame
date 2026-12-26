import { test } from 'node:test'
import assert from 'node:assert/strict'
import { loadReaction } from '../src/lib/feedback-reactions.mjs'

const read = (request, id, token = 'a', source = 'COMMENT', signal = new AbortController().signal) =>
  loadReaction(request, source, id, token, signal)

test('60 buttons share a request and match reordered, missing and duplicate IDs without losing precision', async () => {
  const ids = Array.from({ length: 60 }, (_, i) => String(9000000000000000000n + BigInt(i)))
  const calls = []
  const request = options => {
    calls.push(options)
    return { data: ids.slice(1).reverse().map(itemId => ({ itemId, likes: 0, liked: false })) }
  }
  const states = await Promise.all([...ids, ids[1]].map(id => read(request, id)))
  assert.deepEqual(calls, [{ url: '/feedback/reactions/batch', method: 'POST', authToken: 'a', data: { source: 'COMMENT', itemIds: ids } }])
  assert.equal(states[0], undefined)
  assert.deepEqual(states.slice(1).map(state => state.itemId), [...ids.slice(1), ids[1]])
})

test('large threads split into bounded requests and unmounted buttons skip dispatch', async () => {
  const sizes = []
  const request = ({ data }) => { sizes.push(data.itemIds.length); return { data: [] } }
  const controller = new AbortController()
  const canceled = read(request, 1, 'other', 'COMMENT', controller.signal)
  controller.abort()
  await Promise.all(Array.from({ length: 201 }, (_, i) => read(request, i + 1)))
  assert.equal(await canceled, undefined)
  assert.deepEqual(sizes, [100, 100, 1])
})

test('a late read cannot cross users or sources and canceling one consumer preserves its peers', async () => {
  const controller = new AbortController()
  const request = ({ authToken, data }) => ({ data: [{ itemId: 1, source: data.source, liked: authToken === 'a' }] })
  const old = read(request, 1, 'a', 'COMMENT', controller.signal)
  const peer = read(request, 1)
  const current = read(request, 1, 'b')
  const bullet = read(request, 1, 'a', 'DANMAKU')
  await Promise.resolve()
  controller.abort()
  assert.equal(await old, undefined)
  assert.equal((await peer).liked, true)
  assert.equal((await current).liked, false)
  assert.equal((await bullet).source, 'DANMAKU')
})

test('failed batch rejects every reader and the next render can retry', async () => {
  const request = () => { throw new Error('offline') }
  await Promise.all([1, 2].map(id => assert.rejects(read(request, id), /offline/)))
  assert.equal((await read(() => ({ data: [{ itemId: 1, likes: 7 }] }), 1)).likes, 7)
})
