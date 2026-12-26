import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { sessionFixture } from './helpers/session-fixture.mjs'

test('unknown follow state, self and stale actors never send a relationship mutation', async () => {
  const f = sessionFixture()
  try {
    let sent = 0
    f.business.defaults.adapter = async config => {
      sent++
      return { data: { code: 200, data: true }, status: 200, config }
    }
    for (const state of [undefined, null, false, '0', '1', -1, 3]) {
      await f.users.handleFocusAction('alice', 'creator', state)
    }
    await f.users.handleFocusAction('alice', 'alice', 0)
    await f.users.handleFocusAction('other', 'creator', 1)
    assert.equal(sent, 0)
    assert.equal(f.users.user.following, undefined)
  } finally { f.close() }
})

test('only a successful follow change for the current session updates the stored count', async () => {
  const f = sessionFixture()
  try {
    let finish
    f.business.defaults.adapter = config => new Promise(resolve => {
      finish = () => resolve({ data: { code: 200, data: true }, status: 200, config })
    })
    for (const [type, expected] of [[0, 1], [1, 0], [0, 7]]) {
      const pending = f.users.handleFocusAction('alice', 'creator', type)
      await new Promise(resolve => setImmediate(resolve))
      if (expected === 7) f.users.login({ userId: 'bob', token: 'fixture-new-token', following: 7 })
      finish()
      await pending
      assert.equal(f.users.user.following, expected)
      assert.equal(JSON.parse(localStorage.getItem('TIANMU_USER')).following, expected)
    }
  } finally { f.close() }
})

test('out-of-order follow results count only confirmed changes and keep mutual unfollows nonnegative', async () => {
  const f = sessionFixture()
  try {
    f.users.login({ ...f.users.user, following: 10 })
    const finish = new Map()
    f.business.defaults.adapter = config => new Promise(resolve => {
      const { creatorId } = JSON.parse(config.data)
      finish.set(creatorId, data => resolve({ data: { code: 200, data }, status: 200, config }))
    })
    const check = count => {
      const stored = JSON.parse(localStorage.getItem('TIANMU_USER'))
      assert.equal(f.users.user.following, count)
      assert.equal(stored.following, count)
      assert.equal('follow' in stored, false)
    }
    const pending = [0, 0, 1, 2].map((type, id) => f.users.handleFocusAction('alice', id, type))
    await new Promise(resolve => setImmediate(resolve))
    finish.get(1)(true)
    await pending[1]
    check(11)
    finish.get(2)(false)
    assert.equal(await pending[2], undefined)
    check(11)
    finish.get(3)(true)
    await pending[3]
    check(10)
    finish.get(0)(true)
    await pending[0]
    check(11)
    f.business.defaults.adapter = async config => ({ data: { code: 200, data: true }, status: 200, config })
    f.users.login({ ...f.users.user, following: 0 })
    await f.users.handleFocusAction('alice', 3, 2)
    check(0)
  } finally { f.close() }
})

test('a follow merges into the latest same-session count without replacing other tab updates', async () => {
  const f = sessionFixture()
  try {
    f.business.defaults.adapter = async config => {
      localStorage.setItem('TIANMU_USER', JSON.stringify({ ...f.users.user, following: '12', coinCount: 6 }))
      return { data: { code: 200, data: true }, status: 200, config }
    }
    await f.users.handleFocusAction('alice', 'creator', 0)
    assert.equal(f.users.user.following, 13)
    const stored = JSON.parse(localStorage.getItem('TIANMU_USER'))
    assert.equal(stored.following, 13)
    assert.equal(stored.coinCount, 6)
  } finally { f.close() }
})

test('a delayed storage notification cannot rewind a newer follow count', async () => {
  const f = sessionFixture()
  try {
    const main = fs.readFileSync(new URL('../src/main.js', import.meta.url), 'utf8')
    const listener = main.slice(main.indexOf("window.addEventListener('storage'"))
    let onStorage
    new Function('window', 'useUserStore', 'TIANMU_USER', listener)(
      { addEventListener: (_, handler) => { onStorage = handler } }, () => f.users, 'TIANMU_USER')
    const old = JSON.stringify({ ...f.users.user, following: 10 })
    localStorage.setItem('TIANMU_USER', old)
    f.business.defaults.adapter = async config => ({ data: { code: 200, data: true }, status: 200, config })
    await f.users.handleFocusAction('alice', 'creator', 0)
    onStorage({ key: 'TIANMU_USER', newValue: old })
    assert.equal(f.users.user.following, 11)
    localStorage.removeItem('TIANMU_USER')
    onStorage({ key: 'TIANMU_USER', newValue: null })
    assert.equal(f.users.isLogin, false)
  } finally { f.close() }
})

test('a queued follow cannot run under a replacement token', async () => {
  const f = sessionFixture()
  try {
    let sent = false
    f.business.defaults.adapter = () => { sent = true; throw new Error('unexpected request') }
    const pending = f.users.handleFocusAction('alice', 'creator', 0)
    f.users.login({ userId: 'alice', token: 'fixture-new-token', following: 5 })
    await pending
    assert.equal(sent, false)
    assert.equal(f.users.user.following, 5)
  } finally { f.close() }
})

test('a submission merges into the latest stored counters for the same session', () => {
  const f = sessionFixture()
  try {
    localStorage.setItem('TIANMU_USER', JSON.stringify({ ...f.users.user, videoCount: 7, following: 9 }))
    f.users.updateVideoCount(f.users.user.token)
    const user = JSON.parse(localStorage.getItem('TIANMU_USER'))
    assert.equal(user.videoCount, 8)
    assert.equal(user.following, 9)
    assert.equal(f.users.user.videoCount, 8)
  } finally { f.close() }
})

test('a late follow or submission cannot restore a session removed in another tab', async () => {
  const f = sessionFixture()
  try {
    const token = f.users.user.token
    f.users.updateVideoCount(token)
    assert.equal(JSON.parse(localStorage.getItem('TIANMU_USER')).videoCount, 1)
    f.business.defaults.adapter = async config => {
      localStorage.removeItem('TIANMU_USER')
      return { data: { code: 200, data: true }, status: 200, config }
    }
    await f.users.handleFocusAction('alice', 'creator', 0)
    f.users.updateVideoCount(token)
    assert.equal(localStorage.getItem('TIANMU_USER'), null)
    assert.equal(f.users.user.videoCount, 1)
    assert.equal(f.users.user.following, undefined)
  } finally { f.close() }
})

const rejected = () => new Response(JSON.stringify({ code: 'UNAUTHORIZED' }), { status: 401, headers: { 'Content-Type': 'application/json' } })

test('logout clears only the session that sent it, including across tabs', async () => {
  for (const rotation of ['none', 'same-tab', 'other-tab']) {
    const f = sessionFixture()
    try {
      let finish
      f.business.defaults.adapter = config => new Promise(resolve => {
        finish = () => resolve({ data: { code: 200, data: true }, status: 200, config })
      })
      const pending = f.users.handleLogout()
      await new Promise(resolve => setImmediate(resolve))
      const next = { userId: 'alice', token: 'fixture-new-token' }
      if (rotation === 'same-tab') f.users.login(next)
      if (rotation === 'other-tab') localStorage.setItem('TIANMU_USER', JSON.stringify(next))
      finish()
      await pending
      assert.equal(f.users.isLogin, rotation !== 'none')
      assert.deepEqual(JSON.parse(localStorage.getItem('TIANMU_USER')), rotation === 'none' ? null : next)
    } finally { f.close() }
  }
})

test('logout cannot send a newly rotated token while waiting for the request interceptor', async () => {
  const f = sessionFixture()
  try {
    let sent = false
    f.business.defaults.adapter = () => { sent = true; throw new Error('unexpected request') }
    const pending = f.users.handleLogout()
    f.users.login({ userId: 'alice', token: 'fixture-new-token' })
    await pending
    assert.equal(sent, false)
    assert.equal(f.users.user.token, 'fixture-new-token')
  } finally { f.close() }
})

test('expired send clears private state but keeps the assistant open for login', async () => {
  const f = sessionFixture(); globalThis.fetch = async () => rejected()
  try {
    await assert.rejects(f.api.createAgentRun({ message: 'test' }, 'same-request'), { code: 'UNAUTHORIZED' })
    assert.equal(f.users.isLogin, false); assert.equal(f.users.sessionExpired, true)
    assert.equal(f.assistant.open, true); assert.equal(f.assistant.turns.length, 0); assert.equal(f.assistant.focus, '')
  } finally { f.close() }
})

test('late 401 from an old token cannot log out the new session or erase its conversation', async () => {
  const f = sessionFixture(); let reply; const requests = []
  globalThis.fetch = (path, options) => { requests.push(options); return new Promise(resolve => { reply = resolve }) }
  try {
    const pending = f.api.createAgentRun({ message: 'test' }, 'same-request')
    f.users.login({ userId: 'alice', token: 'fixture-new-token' })
    assert.equal(f.assistant.open, true); assert.equal(f.assistant.turns.length, 1)
    reply(rejected()); await assert.rejects(pending, { code: 'AUTH_SESSION_CHANGED' })
    assert.equal(f.users.user.token, 'fixture-new-token'); assert.equal(f.assistant.focus, '尚未发送的内容')
    assert.equal(requests.length, 1); assert.equal(requests[0].headers.Authorization, 'Bearer fixture-old-token')
  } finally { f.close() }
})

test('identity change clears the previous account data while leaving the panel available', () => {
  const f = sessionFixture()
  try {
    f.users.login({ userId: 'bob', token: 'fixture-other-token' })
    assert.equal(f.assistant.open, true); assert.equal(f.assistant.turns.length, 0); assert.equal(f.assistant.focus, '')
    assert.equal(f.users.expireSession('Bearer fixture-old-token'), false); assert.equal(f.users.user.userId, 'bob')
  } finally { f.close() }
})

test('aborted old send never expires the current session', async () => {
  const f = sessionFixture(), controller = new AbortController(); let reply
  globalThis.fetch = () => new Promise(resolve => { reply = resolve })
  try {
    const pending = f.api.createAgentRun({ message: 'test' }, 'request', controller.signal)
    controller.abort(); reply(rejected()); await assert.rejects(pending, { name: 'AbortError' })
    assert.equal(f.users.isLogin, true); assert.equal(f.assistant.turns.length, 1)
  } finally { f.close() }
})

test('business response with expired old credentials cannot invalidate a refreshed login', async () => {
  const f = sessionFixture(); let reply, captured
  try {
    const pending = f.business({ url: '/user/online', adapter: config => { captured = config; return new Promise(resolve => { reply = resolve }) } })
    await new Promise(resolve => setImmediate(resolve))
    f.users.login({ userId: 'alice', token: 'fixture-new-token' })
    reply({ data: { code: 50005, message: '未登录' }, status: 200, statusText: 'OK', headers: {}, config: captured })
    await pending.then(() => assert.fail('should reject old request'), reason => assert.equal(reason, '登录信息已更新，请重试本次操作'))
    assert.equal(f.users.user.token, 'fixture-new-token'); assert.equal(f.assistant.open, true)
  } finally { f.close() }
})

test('business HTTP 401 expires only its current credential and leaves the login panel open', async () => {
  const f = sessionFixture()
  try {
    const pending = f.business({ url: '/user/online', adapter: config => {
      const error = Object.assign(new Error('Unauthorized'), { config, response: { status: 401 } })
      return Promise.reject(error)
    } })
    await assert.rejects(pending, /Unauthorized/)
    assert.equal(f.users.isLogin, false); assert.equal(f.users.sessionExpired, true)
    assert.equal(f.assistant.open, true); assert.equal(f.assistant.turns.length, 0)
  } finally { f.close() }
})

test('cross-tab storage rotation cannot be erased by an older request before state synchronization', async () => {
  const f = sessionFixture(); let reply
  globalThis.fetch = () => new Promise(resolve => { reply = resolve })
  try {
    const pending = f.api.createAgentRun({ message: 'test' }, 'request')
    const current = JSON.stringify({ userId: 'alice', token: 'fixture-other-tab-token' })
    localStorage.setItem('TIANMU_USER', current)
    reply(rejected()); await assert.rejects(pending, { code: 'AUTH_SESSION_CHANGED' })
    assert.equal(JSON.parse(localStorage.getItem('TIANMU_USER')).token, 'fixture-other-tab-token')
    f.users.syncStoredUser(current)
    assert.equal(f.users.user.token, 'fixture-other-tab-token'); assert.equal(f.assistant.turns.length, 1)
    f.users.syncStoredUser(null)
    assert.equal(f.assistant.turns.length, 0); assert.equal(f.assistant.open, true)
  } finally { f.close() }
})
