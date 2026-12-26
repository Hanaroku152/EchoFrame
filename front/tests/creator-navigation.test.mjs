import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { JSDOM } from 'jsdom'

const { window } = new JSDOM('<div id="app"></div>', { url: 'https://example.test/' })
for (const key of ['window', 'document', 'history', 'location', 'Element', 'SVGElement']) globalThis[key] = window[key]
globalThis.ResizeObserver = class { observe() {} disconnect() {} }
window.Element.prototype.scrollIntoView = () => {}
const { compile, computed, createApp, markRaw, ref, watch } = await import('vue')
const { createMemoryHistory, createRouter, useRoute } = await import('vue-router')
const { getActivePinia, mapState, mapActions } = await import('pinia')
const { sessionFixture } = await import('./helpers/session-fixture.mjs')

const source = path => fs.readFileSync(new URL('../src/' + path, import.meta.url), 'utf8')
const flush = () => new Promise(resolve => setImmediate(resolve))
const find = selector => document.querySelector(selector)
const stub = () => null

// Mount the real profile, follow buttons and comment components without the media player.
async function mount(t, path, tags = {}, controls = {}) {
  const f = sessionFixture()
  const requests = [], errors = [], confirmations = []
  const request = config => new Promise((resolve, reject) => requests.push({
    ...config, reject, finish: data => resolve({ code: 200, data }),
  }))
  const api = file => source(file).replace(/^import .*$/gm, '').replace(/^export /gm, '')
  const bindings = {
    computed, ref, watch, markRaw, useRoute, mapState, mapActions, request,
    useUserStore: () => f.users, useAssistantStore: () => f.assistant,
    ElMessage: { error: error => errors.push(error), success: stub, warning: stub },
    ElMessageBox: { confirm: () => new Promise(resolve => confirmations.push(resolve)) },
    VAvatar: stub, HeaderBar: stub, FeedbackLikeButton: stub, EchoMark: stub, Artplayer: stub,
    DanmuBox: stub, VideoSmallCard: stub, createHistoryRecorder: () => controls.history || stub, handleNum: String,
    WebSocket: class { close() {} }, getDanmuWSUrl: stub,
    mediaVideoUrl: stub, mediaUrl: stub, compactInteractionCount: stub, fullInteractionCount: stub,
    formatStandardDateTime: stub, createDanmakuHistoryLoader: () => ({ ensure: stub, stop: stub }),
    fetchVideoDetail: controls.detail || (async (_, videoId) => ({ code: 200, data: {
      videoDetailsResponse: { videoId, userId: 'author' + videoId, commentCount: Number(videoId), tags: tags[videoId] },
      tripleActionResponse: {},
    } })),
  }
  const run = script => new Function(...Object.keys(bindings), script)(...Object.values(bindings))
  Object.assign(bindings, new Function('request', api('api/user.js') + '\n' + api('api/video.js') +
    '\nreturn { fetchUserInfo, fetchReplies, fetchCommentList, fetchDeleteComment, fetchSendComment, fetchLikeVideo, fetchLikeVideoCancel, fetchCollectVideo, fetchCollectVideoCancel, fetchCoinVideo, fetchTripleVideo }')(request))
  bindings.useCreatorProfile = run(api('composables/useCreatorProfile.js') + '\nreturn useCreatorProfile')
  function component(file, select = template => template) {
    const vue = source(file + '.vue')
    const script = vue.split('<script>')[1].split('</script>')[0].replace(/^import [^;]+;/gm, '')
    const options = run(script.replace('export default', 'return'))
    options.render = compile(select(vue.match(/<template>([\s\S]*?)<\/template>/)[1]))
    return options
  }
  for (const name of ['ReplyTextarea', 'SubComment', 'CommentTree', 'CommentIndex']) {
    bindings[name] = component('components/Comment/' + name)
  }
  const video = component('views/detail/VideoDetail', template =>
    template.match(/<div class="video-tag-container"[^]*?<\/div>\s*<\/div>/)[0] +
    template.slice(template.indexOf('<div class="video-toolbar-container"'), template.indexOf('<!-- 视频简介和评论区')) +
    template.match(/<CommentIndex[^]*?<\/CommentIndex>/)[0] +
    template.match(/<div\s+class="up-info__btn-panel"[^]*?<\/div>/)[0])
  delete video.mounted
  Object.assign(video.methods, { loadRecommendations: stub, isDescTooLong: stub })
  video.mounted = function () { controls.vm = this; this.connectWebSocket() }
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/user/:userId', component: component('views/user/UserView') },
    { path: '/video/:videoId', component: video },
    { path: '/:pathMatch(.*)*', component: { render: stub } },
  ] })
  const app = createApp({ render: compile(source('App.vue').match(/<router-view[^>]*>/)[0]) })
  app.use(getActivePinia()).use(router)
  const go = async url => { await router.push(url); await flush() }
  await go(path)
  app.mount('#app')
  t.after(() => { app.unmount(); f.close(); assert.deepEqual(errors, []) })
  await flush()
  const calls = url => requests.filter(r => r.url === url)
  return { ...f, go, calls, errors, confirmations, profiles: () => calls('/user/info'), pages: () => calls('/video/comment/list') }
}

test('navigation freezes playback writes immediately and a failed replacement never restores the old target', async t => {
  const saved = []
  let reject
  const controls = {
    history: (...args) => saved.push(args),
    detail: (_, id) => id === '101'
      ? Promise.resolve({ code: 200, data: { videoDetailsResponse: { videoId: id, userId: 'owner' }, tripleActionResponse: {} } })
      : new Promise((_, fail) => { reject = fail }),
  }
  const f = await mount(t, '/video/101', {}, controls)
  const vm = controls.vm
  vm.recordWatchProgress(8000)
  await f.go('/video/202')
  vm.recordWatchProgress(15000)
  vm.handleCoin()
  assert.deepEqual(saved, [['alice', '101', 8]])
  assert.equal(f.calls('/video/coin').length, 0)
  reject(new Error('offline'))
  await flush()
  assert.equal(vm.videoDetail.videoId, undefined)
  assert.ok(vm.detailError)
})

test('late interaction writes cannot change the new account and stale sockets cannot log it out', async t => {
  const controls = {}
  const f = await mount(t, '/video/101', {}, controls)
  const vm = controls.vm
  const socket = vm.socket
  const late = vm.handleCoin()
  const coin = f.calls('/video/coin')[0]
  socket.onmessage({ data: '{"type":3}' })
  f.users.login({ userId: 'bob', token: 'next', coinCount: 10 })
  await flush()
  assert.equal(f.users.user.token, 'next')
  assert.notEqual(vm.socket, socket)
  assert.equal(coin.authToken, 'fixture-old-token')
  f.calls('/video/interactions')[0].finish({ likeId: '42', coin: false })
  coin.finish(true)
  await late
  await flush()
  assert.equal(f.users.user.coinCount, 10)
  assert.equal(vm.isCoin, false)
  assert.equal(vm.likeId, '42')
  vm.socket.onmessage({ data: '{"type":3}' })
  await flush()
  assert.equal(f.users.isLogin, false)
})

test('interaction writes use the current session, ignore doubles and charge only newly added coins', async t => {
  const controls = {}
  const f = await mount(t, '/video/101', {}, controls)
  f.users.login({ ...f.users.user, coinCount: 5 })
  const vm = controls.vm
  vm.likeCount = vm.favoriteCount = vm.coinCount = 0
  for (const [method, path, result] of [
    ['handleGood', '/video/like', '33'], ['handleGood', '/video/cancel/like', true],
    ['handleCollect', '/video/favorite', '44'], ['handleCollect', '/video/cancel/favorite', true],
    ['handleCoin', '/video/coin', true], ['handleTriple', '/video/triple/action', { likeId: '55', favoriteId: '66', coin: false }],
  ]) {
    const pending = vm[method]()
    vm[method]()
    const writes = f.calls(path)
    assert.equal(writes.length, 1)
    assert.equal(writes[0].authToken, f.users.user.token)
    assert.equal(writes[0].data.videoId, '101')
    writes[0].finish(result)
    await pending
  }
  assert.deepEqual([vm.likeId, vm.favoriteId, vm.isCoin], ['55', '66', true])
  assert.deepEqual([vm.likeCount, vm.favoriteCount, vm.coinCount], [1, 1, 1])
  assert.equal(f.users.user.coinCount, 4)
  assert.equal(JSON.parse(localStorage.getItem('TIANMU_USER')).coinCount, 4)
})

test('an old video response cannot settle a new interaction on the same account', async t => {
  const controls = {}
  const f = await mount(t, '/video/101', {}, controls)
  const vm = controls.vm
  const pending = vm.handleGood()
  await f.go('/video/202')
  f.calls('/video/like')[0].finish('stale')
  await pending
  assert.equal(vm.isLike, false)
  assert.notEqual(vm.likeId, 'stale')
})

test('malformed legacy tags never break playback details or later tag search links', async t => {
  const f = await mount(t, '/video/101', { 101: '[bad', 202: '{}', 303: '["C++",null,3," "]' })
  assert.equal(find('.video-tag-container'), null)
  assert.equal(find('.total-reply').textContent, '101')
  await f.go('/video/202')
  assert.equal(find('.video-tag-container'), null)
  await f.go('/video/303')
  assert.equal(document.querySelectorAll('.tag-link').length, 1)
  assert.equal(find('.tag-link').textContent, 'C++')
  assert.equal(new URL(find('.tag-link').href).searchParams.get('keyword'), 'C++')
})

test('profile waits for known state, ignores duplicate clicks and refreshes after a successful follow', async t => {
  const f = await mount(t, '/user/creator')
  const button = () => find('.action-btn')
  assert.equal(button(), null)
  f.profiles()[0].reject('offline')
  await flush()
  assert.deepEqual(f.errors.splice(0), ['offline'])
  assert.equal(button(), null)
  await f.go('/user/other')
  f.profiles().at(-1).finish({ userId: 'other', follow: 0 })
  await flush()
  assert.equal(button().textContent.trim(), '+ 关注')
  const writes = []
  f.business.defaults.adapter = config => new Promise(resolve => writes.push({
    url: config.url, body: JSON.parse(config.data),
    finish: () => resolve({ data: { code: 200, data: true }, status: 200, config }),
  }))
  button().click()
  button().click()
  await flush()
  assert.equal(button().disabled, true)
  assert.equal(writes.length, 1)
  assert.equal(writes[0].url, '/user/follow')
  assert.deepEqual(writes[0].body, { userId: 'alice', creatorId: 'other' })
  writes[0].finish()
  await flush()
  f.profiles().at(-1).finish({ userId: 'other', follow: 2 })
  await flush()
  assert.equal(button().textContent.trim(), '已互粉')
  assert.equal(f.users.user.following, 1)
  button().click()
  await flush()
  assert.equal(writes[1].url, '/user/chanel/follow')
  writes[1].finish()
  await flush()
  assert.equal(f.users.user.following, 0)
})

test('late author responses and a session switch cannot supply another viewer’s follow state', async t => {
  const f = await mount(t, '/video/101')
  let writes = 0
  f.business.defaults.adapter = async config => {
    writes++
    return { data: { code: 200, data: true }, status: 200, config }
  }
  const first = f.profiles()[0]
  await f.go('/video/202')
  assert.equal(first.signal.aborted, true)
  assert.equal(find('.follow-btn'), null)
  f.profiles().at(-1).finish({ userId: 'author202', follow: 1 })
  await flush()
  first.finish({ userId: 'author101', follow: 0 })
  await flush()
  assert.equal(find('.follow-btn').textContent.trim(), '已关注')
  f.users.login({ userId: 'bob', token: 'fixture-bob' })
  find('.follow-btn').click()
  await flush()
  assert.equal(writes, 0)
  assert.equal(find('.follow-btn'), null)
  assert.equal(f.profiles().at(-1).data.userId, 'bob')
  f.profiles().at(-1).finish({ userId: 'author101', follow: 1 })
  await flush()
  assert.equal(find('.follow-btn'), null)
})

test('a follow completing after navigation updates the viewer count without changing the new author', async t => {
  const f = await mount(t, '/video/101')
  f.profiles()[0].finish({ userId: 'author101', follow: 0 })
  await flush()
  let finish
  f.business.defaults.adapter = config => new Promise(resolve => {
    assert.equal(JSON.parse(config.data).creatorId, 'author101')
    finish = () => resolve({ data: { code: 200, data: true }, status: 200, config })
  })
  find('.follow-btn').click()
  await flush()
  await f.go('/video/202')
  f.profiles().at(-1).finish({ userId: 'author202', follow: 2 })
  await flush()
  finish()
  await flush()
  assert.equal(f.users.user.following, 1)
  assert.equal(f.profiles().length, 2)
  assert.equal(find('.follow-btn').textContent.trim(), '已互粉')
  assert.equal(find('.follow-btn').disabled, false)
})

const page = (video, number = 1) => ({ page: number, total: 41, items: [{
  userId: 'alice', commentId: '10', content: video + '/' + number,
  children: [{ userId: 'alice', commentId: '11', parentCommentId: '10', content: 'reply' }],
}] })

test('reply previews expand once per cursor and never append to the next video', async t => {
  const f = await mount(t, '/video/101')
  const data = page(101)
  data.items[0].moreReplies = true
  f.pages()[0].finish(data)
  await flush()
  assert.equal(f.pages()[0].params.preview, true)
  find('.view-more-btn').click()
  find('.view-more-btn').click()
  assert.equal(f.calls('/video/comment/replies').length, 1)
  const request = f.calls('/video/comment/replies')[0]
  assert.deepEqual(request.params, { videoId: '101', root: '10', before: '11', beforeTime: undefined })
  request.finish({ items: [{ commentId: '9', parentCommentId: '5', content: 'nested reply' }], hasMore: true })
  await flush()
  assert.match(document.body.textContent, /nested reply/)
  find('.view-more-btn').click()
  const late = f.calls('/video/comment/replies')[1]
  await f.go('/video/202')
  f.pages()[1].finish(page(202))
  late.finish({ items: [{ commentId: '8', content: 'old reply' }], hasMore: false })
  await flush()
  assert.ok(late.signal.aborted)
  assert.doesNotMatch(document.body.textContent, /old reply/)
})

test('a video switch resets page, reply target and draft even with a late pagination response', async t => {
  const f = await mount(t, '/video/101')
  f.pages()[0].finish(page(101))
  await flush()
  find('.comment-pagination button:last-child').click()
  f.pages()[1].finish(page(101, 2))
  await flush()
  find('.reply-btn').click()
  await flush()
  assert.ok(find('.reply-box-container textarea'))
  const input = find('.main-reply-box textarea')
  input.value = 'first video'
  input.dispatchEvent(new window.Event('input'))
  find('.comment-pagination button:last-child').click()
  await f.go('/video/202')
  assert.deepEqual(f.pages().map(r => [r.params.videoId, r.params.page]), [['101', 1], ['101', 2], ['101', 3], ['202', 1]])
  assert.equal(f.pages()[2].signal.aborted, true)
  f.pages()[3].finish(page(202))
  f.pages()[2].finish(page(101, 3))
  await flush()
  assert.equal(find('.reply-content').textContent, '202/1')
  assert.equal(find('.main-reply-box textarea').value, '')
  assert.equal(find('.reply-box-container'), null)
  assert.equal(find('.comment-pagination button').disabled, true)
  await f.go('/video/202?t=10')
  assert.equal(f.pages().length, 4)
})

test('late comment writes and pending confirmations cannot touch a remounted video', async t => {
  const f = await mount(t, '/video/101')
  f.pages()[0].finish(page(101))
  await flush()
  const input = find('.main-reply-box textarea')
  input.focus()
  input.value = 'original'
  input.dispatchEvent(new window.Event('input'))
  await flush()
  find('.main-reply-box .send-text').click()
  find('.root-reply-container .operation-option').click()
  f.confirmations[0]()
  await flush()
  find('.sub-reply-item .operation-option').click()
  const send = f.calls('/video/create/comment')[0]
  const remove = f.calls('/video/delete/comment')[0]
  assert.equal(send.data.videoId, '101')
  assert.equal(remove.data.videoId, '101')
  assert.equal(remove.authToken, 'fixture-old-token')
  await f.go('/video/202')
  await f.go('/video/101')
  f.pages().at(-1).finish(page(101))
  await flush()
  f.confirmations[1]()
  remove.finish(true)
  send.finish({ commentId: '12' })
  await flush()
  assert.equal(f.calls('/video/delete/comment').length, 1)
  assert.equal(f.pages().length, 3)
  assert.equal(find('.total-reply').textContent, '101')
  assert.equal(find('.reply-content').textContent, '101/1')
})

test('replying and deleting on the active video still update the thread and count once', async t => {
  const f = await mount(t, '/video/101')
  f.pages()[0].finish(page(101))
  await flush()
  find('.reply-btn').click()
  await flush()
  const input = find('.reply-box-container textarea')
  input.value = 'new reply'
  input.dispatchEvent(new window.Event('input'))
  await flush()
  find('.reply-box-container .send-text').click()
  const send = f.calls('/video/create/comment')[0]
  assert.equal(send.data.parentCommentId, '10')
  send.finish({ ...send.data, commentId: '12' })
  await flush()
  assert.equal(find('.sub-reply-item .reply-content').textContent.trim(), 'new reply')
  assert.equal(find('.total-reply').textContent, '102')
  find('.sub-reply-item .operation-option').click()
  f.confirmations[0]()
  await flush()
  const remove = f.calls('/video/delete/comment')[0]
  assert.deepEqual(remove.data, { id: '12', videoId: '101' })
  remove.finish(true)
  await flush()
  assert.equal(find('.sub-reply-item .reply-content').textContent.trim(), 'reply')
  assert.equal(find('.total-reply').textContent, '101')
  assert.equal(f.pages().length, 1)
})

async function toolbar(t) {
  const controls = {}
  const f = await mount(t, '/video/101', {}, controls)
  const vm = controls.vm
  const button = find('.video-toolbar-left-item')
  let captured
  button.setPointerCapture = id => { captured = id }
  button.hasPointerCapture = id => captured === id
  button.releasePointerCapture = () => { captured = null }
  button.getBoundingClientRect = () => ({ left: 0, right: 100, top: 0, bottom: 50 })
  const pointer = (type, x = 10, id = 1, key = 0) => {
    const event = new window.MouseEvent(type, { bubbles: true, button: key, clientX: x, clientY: 10 })
    Object.assign(event, { pointerId: id, isPrimary: id === 1 })
    button.dispatchEvent(event)
  }
  const down = (key = 0) => {
    pointer('pointerdown', 10, 1, key)
    pointer('mousedown', 10, 1, key)
  }
  const up = (key = 0) => {
    pointer('pointerup', 10, 1, key)
    pointer('mouseup', 10, 1, key)
  }
  for (const canvas of document.querySelectorAll('canvas')) {
    canvas.getContext = () => ({ scale() {} })
  }
  const oldRatio = globalThis.devicePixelRatio
  globalThis.devicePixelRatio = 1
  t.after(() => { globalThis.devicePixelRatio = oldRatio })
  vm.initAllinVar()
  vm.drawProgress = stub
  const previousFrame = globalThis.requestAnimationFrame
  let timestamp = 0
  globalThis.requestAnimationFrame = callback => queueMicrotask(() => callback(timestamp += 1000))
  t.after(() => { globalThis.requestAnimationFrame = previousFrame })
  vm.triggerScaleAnimation = stub
  vm.pressDelay = 0
  const tick = () => new Promise(resolve => setTimeout(resolve, 10))
  return { f, vm, down, up, pointer, tick }
}

test('releasing outside the like button or cancelling a press never spends a coin', async t => {
  const { f, down, pointer, tick } = await toolbar(t)
  down()
  pointer('pointermove', 150)
  pointer('pointerup', 150)
  document.body.dispatchEvent(new window.MouseEvent('mouseup', { bubbles: true }))
  await tick()
  assert.equal(f.calls('/video/triple/action').length, 0)
  for (const cancel of ['pointercancel', 'lostpointercapture', 'blur']) {
    down()
    if (cancel === 'blur') window.dispatchEvent(new window.Event('blur'))
    else pointer(cancel)
    await tick()
  }
  assert.equal(f.calls('/video/triple/action').length, 0)
  assert.equal(f.calls('/video/like').length, 0)
})

test('right click is ignored, a short press likes and a held press triples exactly once', async t => {
  const { f, down, up, tick } = await toolbar(t)
  down(2)
  up(2)
  assert.equal(f.calls('/video/like').length, 0)
  down()
  up()
  assert.equal(f.calls('/video/like').length, 1)
  f.calls('/video/like')[0].finish('liked')
  await flush()
  down()
  await tick()
  up()
  assert.equal(f.calls('/video/triple/action').length, 1)
  f.calls('/video/triple/action')[0].finish({ favoriteId: 'saved', coin: true })
  await flush()
  assert.equal(f.calls('/video/cancel/like').length, 0)
})

test('leaving playback detaches canvas resize work and cancels a pending hold', async t => {
  const { f, vm, down, tick } = await toolbar(t)
  let calls = 0
  vm.resizeCanvas = () => { calls++ }
  down()
  await f.go('/elsewhere')
  await tick()
  window.dispatchEvent(new window.Event('resize'))
  assert.equal(calls, 0)
  assert.equal(f.calls('/video/triple/action').length, 0)
})

test('late coin and triple receipts belong to the same wallet but not the next video', async t => {
  const controls = {}
  const f = await mount(t, '/video/101', {}, controls)
  f.users.login({ ...f.users.user, coinCount: 5 })
  const vm = controls.vm
  for (const [action, url, result, video, balance] of [
    ['handleCoin', '/video/coin', true, 202, 4],
    ['handleTriple', '/video/triple/action', { coin: true, likeId: 'old' }, 303, 3],
    ['handleTriple', '/video/triple/action', { coin: false }, 404, 3],
  ]) {
    const pending = vm[action]()
    await f.go('/video/' + video)
    f.calls(url).at(-1).finish(result)
    await pending
    assert.equal(f.users.user.coinCount, balance)
    assert.equal(JSON.parse(localStorage.getItem('TIANMU_USER')).coinCount, balance)
    assert.equal(vm.isCoin, false)
    assert.equal(vm.isLike, false)
  }
})

async function commentsOnPage(t) {
  const f = await mount(t, '/video/101')
  f.pages()[0].finish(page(101))
  await flush()
  return f
}

async function typeComment(value, box = '.main-reply-box') {
  const input = find(box + ' textarea')
  input.focus()
  input.value = value
  input.dispatchEvent(new window.Event('input'))
  await flush()
  return input
}

test('an account change drops drafts, reply targets and a pending delete confirmation', async t => {
  const f = await commentsOnPage(t)
  await typeComment('alice draft')
  find('.reply-btn').click()
  await flush()
  await typeComment('private reply', '.reply-box-container')
  find('.root-reply-container .operation-option').click()
  f.users.login({ userId: 'bob', token: 'next' })
  await flush()
  f.confirmations[0]()
  await flush()
  assert.equal(find('.main-reply-box textarea').value, '')
  assert.equal(find('.reply-box-container'), null)
  assert.equal(f.calls('/video/delete/comment').length, 0)
})

test('a late send cannot erase a different account’s draft or change its count', async t => {
  const f = await commentsOnPage(t)
  await typeComment('alice')
  find('.main-reply-box .send-text').click()
  const send = f.calls('/video/create/comment')[0]
  f.users.login({ userId: 'bob', token: 'next' })
  await flush()
  await typeComment('bob')
  send.finish({ commentId: '23' })
  await flush()
  assert.equal(find('.main-reply-box textarea').value, 'bob')
  assert.equal(find('.total-reply').textContent, '101')
  assert.equal(send.authToken, 'fixture-old-token')
})

test('a pending send preserves the next draft and accepts one click per request', async t => {
  const f = await commentsOnPage(t)
  const input = await typeComment('one')
  const button = find('.main-reply-box .send-text')
  button.click()
  button.click()
  await typeComment('two')
  const sends = f.calls('/video/create/comment')
  sends[0].finish({ commentId: '12' })
  await flush()
  assert.equal(input.value, 'two')
  assert.equal(sends.length, 1)
  assert.equal(button.disabled, false)
  button.click()
  f.calls('/video/create/comment')[1].reject('offline')
  await flush()
  assert.equal(input.value, 'two')
  assert.equal(button.disabled, false)
  assert.match(f.errors.pop(), /offline/)
})

test('switching pages keeps the successful reply count without inserting into another page', async t => {
  const f = await commentsOnPage(t)
  find('.reply-btn').click()
  await flush()
  await typeComment('page one reply', '.reply-box-container')
  find('.reply-box-container .send-text').click()
  const send = f.calls('/video/create/comment')[0]
  find('.comment-pagination button:last-child').click()
  f.pages()[1].finish(page(101, 2))
  await flush()
  send.finish({ ...send.data, commentId: '12' })
  await flush()
  assert.equal(find('.total-reply').textContent, '102')
  assert.doesNotMatch(document.body.textContent, /page one reply/)
})

test('a reply continuation includes the precise time so the previous row may disappear', async t => {
  const f = await mount(t, '/video/101')
  const data = page(101)
  data.items[0].moreReplies = true
  data.items[0].children[0].cursorTime = '1760000000123'
  f.pages()[0].finish(data)
  await flush()
  find('.view-more-btn').click()
  const request = f.calls('/video/comment/replies')[0]
  assert.equal(request.params.beforeTime, '1760000000123')
  request.finish({ items: [{ commentId: '9', parentCommentId: '10', content: 'older reply' }], hasMore: false })
  await flush()
  assert.match(document.body.textContent, /older reply/)
  assert.equal(find('.view-more-btn'), null)
})
