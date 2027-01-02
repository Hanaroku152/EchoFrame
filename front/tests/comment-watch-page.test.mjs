import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import axios from 'axios'
import { parse as parseSfc, compileScript } from '@vue/compiler-sfc'
import { parse as babelParse } from '@babel/parser'
import { JSDOM } from 'jsdom'

const sharedDom = new JSDOM('<!doctype html><html><body><div id="root"></div></body></html>', {
  url: 'http://localhost:8080/platform/comment',
})

const savedGlobals = {
  window: globalThis.window,
  document: globalThis.document,
  navigator: Object.getOwnPropertyDescriptor(globalThis, 'navigator'),
  HTMLElement: globalThis.HTMLElement,
  Element: globalThis.Element,
  Node: globalThis.Node,
  SVGElement: globalThis.SVGElement,
  Event: globalThis.Event,
  CustomEvent: globalThis.CustomEvent,
  MouseEvent: globalThis.MouseEvent,
  KeyboardEvent: globalThis.KeyboardEvent,
  history: globalThis.history,
  location: globalThis.location,
}

globalThis.window = sharedDom.window
globalThis.document = sharedDom.window.document
globalThis.history = sharedDom.window.history
globalThis.location = sharedDom.window.location
Object.defineProperty(globalThis, 'navigator', {
  value: sharedDom.window.navigator,
  configurable: true,
})
globalThis.HTMLElement = sharedDom.window.HTMLElement
globalThis.Element = sharedDom.window.Element
globalThis.Node = sharedDom.window.Node
globalThis.SVGElement = sharedDom.window.SVGElement
globalThis.Event = sharedDom.window.Event
globalThis.CustomEvent = sharedDom.window.CustomEvent
globalThis.MouseEvent = sharedDom.window.MouseEvent
globalThis.KeyboardEvent = sharedDom.window.KeyboardEvent

const Vue = await import('vue')
const VueRouter = await import('vue-router')

test.after(() => {
  sharedDom.window.close()
  globalThis.window = savedGlobals.window
  globalThis.document = savedGlobals.document
  if (savedGlobals.navigator) Object.defineProperty(globalThis, 'navigator', savedGlobals.navigator)
  globalThis.HTMLElement = savedGlobals.HTMLElement
  globalThis.Element = savedGlobals.Element
  globalThis.Node = savedGlobals.Node
  globalThis.SVGElement = savedGlobals.SVGElement
  globalThis.Event = savedGlobals.Event
  globalThis.CustomEvent = savedGlobals.CustomEvent
  globalThis.MouseEvent = savedGlobals.MouseEvent
  globalThis.KeyboardEvent = savedGlobals.KeyboardEvent
  globalThis.history = savedGlobals.history
  globalThis.location = savedGlobals.location
})

function transformEsmToFactory(code) {
  const ast = babelParse(code, { sourceType: 'module' })
  const edits = []
  const imports = []

  for (const node of ast.program.body) {
    if (node.type === 'ImportDeclaration') {
      const spec = node.source.value
      imports.push(spec)
      const src = JSON.stringify(spec)
      const lines = []
      const named = []
      for (const specNode of node.specifiers) {
        if (specNode.type === 'ImportDefaultSpecifier') {
          lines.push(`const ${specNode.local.name} = (typeof __deps[${src}] === 'object' && __deps[${src}] !== null && '__esModule' in __deps[${src}] ? __deps[${src}].default : (typeof __deps[${src}] === 'object' && __deps[${src}] !== null && 'default' in __deps[${src}] ? __deps[${src}].default : __deps[${src}]));`)
        } else if (specNode.type === 'ImportNamespaceSpecifier') {
          lines.push(`const ${specNode.local.name} = __deps[${src}];`)
        } else if (specNode.type === 'ImportSpecifier') {
          const imported = specNode.imported.name || specNode.imported.value
          if (imported === specNode.local.name) named.push(imported)
          else named.push(`${imported}: ${specNode.local.name}`)
        }
      }
      if (named.length) {
        lines.push(`const { ${named.join(', ')} } = __deps[${src}];`)
      }
      edits.push({ start: node.start, end: node.end, text: lines.join(' ') })
    } else if (node.type === 'ExportDefaultDeclaration') {
      edits.push({
        start: node.start,
        end: node.declaration.start,
        text: 'const __default_export__ = ',
      })
    } else if (node.type === 'ExportNamedDeclaration') {
      if (node.declaration) {
        edits.push({
          start: node.start,
          end: node.declaration.start,
          text: '',
        })
        if (node.declaration.id) {
          edits.push({
            start: node.end,
            end: node.end,
            text: `; __exports.${node.declaration.id.name} = ${node.declaration.id.name};`,
          })
        } else if (node.declaration.declarations) {
          const assigns = node.declaration.declarations
            .map((d) => `__exports.${d.id.name} = ${d.id.name};`)
            .join(' ')
          edits.push({ start: node.end, end: node.end, text: `; ${assigns}` })
        }
      } else if (node.specifiers?.length) {
        const assigns = node.specifiers
          .map((s) => `__exports.${s.exported.name} = ${s.local.name};`)
          .join(' ')
        edits.push({ start: node.start, end: node.end, text: assigns })
      }
    }
  }

  let out = code
  for (const edit of edits.sort((a, b) => b.start - a.start)) {
    out = out.slice(0, edit.start) + edit.text + out.slice(edit.end)
  }
  return { code: out, imports }
}

function resolveRelativeFile(fromFile, spec) {
  const base = path.resolve(path.dirname(fromFile), spec)
  for (const candidate of [base, base + '.js', base + '.vue']) {
    if (fs.existsSync(candidate) && fs.statSync(candidate).isFile()) {
      return candidate
    }
  }
  throw new Error(`Cannot resolve relative import "${spec}" from "${fromFile}"`)
}

function resolveChildDeps(fromFile, imports, baseDeps, cache) {
  const resolved = { ...baseDeps }
  for (const spec of imports) {
    if (spec.startsWith('./') || spec.startsWith('../')) {
      const absTarget = resolveRelativeFile(fromFile, spec)
      resolved[spec] = absTarget.endsWith('.vue')
        ? loadVueSfcAbs(absTarget, baseDeps, cache)
        : loadJsModuleAbs(absTarget, baseDeps, cache)
    }
  }
  return resolved
}

function loadJsModuleAbs(absPath, deps = {}, cache = new Map()) {
  if (cache.has(absPath)) return cache.get(absPath)
  const raw = fs.readFileSync(absPath, 'utf8')
  const { code, imports } = transformEsmToFactory(raw)
  const placeholder = {}
  cache.set(absPath, placeholder)
  const localDeps = resolveChildDeps(absPath, imports, deps, cache)
  const fn = new Function(
    '__deps',
    `const __exports = {};\n${code}\nif (typeof __default_export__ !== 'undefined') __exports.default = __default_export__;\nreturn __exports;`
  )
  const result = fn(localDeps)
  Object.assign(placeholder, result)
  return result
}

function loadJsModule(relPath, deps = {}) {
  const absPath = fileURLToPath(new URL(relPath, import.meta.url))
  return loadJsModuleAbs(absPath, deps, new Map())
}

function loadApiModule(requestMock) {
  return loadJsModule('../src/api/commentWatch.js', { '@/lib/request': requestMock })
}

function loadVueSfcAbs(absPath, deps, cache) {
  if (cache.has(absPath)) return cache.get(absPath)
  const source = fs.readFileSync(absPath, 'utf8')
  const { descriptor } = parseSfc(source, { filename: absPath })
  const isSetup = Boolean(descriptor.scriptSetup)
  const compiled = compileScript(descriptor, {
    id: absPath.replace(/[^a-z0-9]/gi, '_'),
    inlineTemplate: isSetup,
  })
  const { code, imports } = transformEsmToFactory(compiled.content)
  const localDeps = resolveChildDeps(absPath, imports, deps, cache)
  const comp = new Function(
    '__deps',
    `const __exports = {};\n${code}\nreturn __default_export__;`
  )(localDeps)
  if (!isSetup && descriptor.template?.content) {
    comp.render = Vue.compile(descriptor.template.content)
  }
  cache.set(absPath, comp)
  return comp
}

function loadVueSfc(relPath, deps = {}) {
  const absPath = fileURLToPath(new URL(relPath, import.meta.url))
  const mergedDeps = {
    vue: Vue,
    '@/lib/media': { mediaUrl: (v) => v || '' },
    ...deps,
  }
  return loadVueSfcAbs(absPath, mergedDeps, new Map())
}

function installDomEnv() {
  document.body.innerHTML = '<div id="root"></div>'
  return {
    restore() {
      document.body.innerHTML = ''
    },
  }
}

async function flushUi() {
  await Promise.resolve()
  await Vue.nextTick()
  await new Promise((r) => setTimeout(r, 0))
  await Vue.nextTick()
}

function makeIconStub(name) {
  return { name, render: () => Vue.h('svg', { 'data-icon': name }) }
}

const ICON_STUBS = {
  ArrowLeft: makeIconStub('ArrowLeft'),
  ArrowRight: makeIconStub('ArrowRight'),
  VideoCamera: makeIconStub('VideoCamera'),
  Upload: makeIconStub('Upload'),
  ChatDotRound: makeIconStub('ChatDotRound'),
  Comment: makeIconStub('Comment'),
  Clock: makeIconStub('Clock'),
  EditPen: makeIconStub('EditPen'),
  Delete: makeIconStub('Delete'),
  Plus: makeIconStub('Plus'),
  VideoPlay: makeIconStub('VideoPlay'),
}


test('commentWatch API client preserves 64-bit String IDs, AbortSignal, and maps cleanly to backend controllers', async () => {
  const calls = []
  const api = loadApiModule((cfg) => {
    calls.push(cfg)
    return Promise.resolve({ code: 200, data: {} })
  })

  const controller = new AbortController()
  const opts = { signal: controller.signal, authUserId: '1888888888888888001' }
  const vid = '1899999999999999991'
  const cid = '1899999999999999992'

  await api.fetchCreatorVideos({ page: 2, status: 2 }, opts)
  await api.updateCreatorVideo(vid, { title: '新标题' }, opts)
  await api.updateCreatorVideoStatus(vid, { expectedStatus: 2, status: 0 }, opts)
  await api.deleteCreatorVideo(vid, opts)
  await api.fetchCreatorFeedback(
    { source: 'COMMENT', page: 1, videoId: vid, replyStatus: 'unreplied', keyword: '降噪' },
    opts
  )
  await api.deleteCreatorFeedback('COMMENT', cid, opts)
  await api.replyCreatorComment(cid, { videoId: vid, content: '感谢支持' }, opts)
  await api.fetchCommentWatchVideos(opts)
  await api.fetchVideoCommentWatch(
    vid,
    { tab: 'draft', page: 1, hidePlayerReplied: true, historyFilter: 'pending_send' },
    opts
  )
  await api.setVideoCommentWatchEnabled(vid, true, opts)
  await api.approveCommentWatchItem(vid, cid, '收到反馈', opts)
  await api.dismissCommentWatchItem(vid, cid, opts)
  await api.batchApproveCommentWatch(vid, [{ commentId: cid, text: '批量回复' }], opts)
  await api.batchDismissCommentWatch(vid, [cid], opts)
  await api.batchUndoCommentWatch(vid, { commentIds: [cid], opType: 'approve', batchKey: '2026-12-19T12:00:00Z' }, opts)
  await api.fetchCommentWatchPendingImpact(vid, opts)
  await api.stopVideoCommentWatch(vid, opts)
  await api.retryCommentWatchItem(vid, cid, '重试正文', opts)
  await api.retractCommentWatchItem(vid, cid, opts)
  await api.fetchCommentWatchDelivery(vid, cid, opts)
  assert.equal(calls.length, 20)
  for (const call of calls) {
    assert.equal(call.signal, controller.signal)
    assert.equal(call.authUserId, '1888888888888888001')
  }

  // Verify String Snowflake IDs are never truncated by Number coercion
  assert.equal(calls[4].params.videoId, vid)
  assert.equal(calls[6].data.videoId, vid)
  assert.equal(calls[12].data.items[0].commentId, cid)
  assert.equal(calls[13].data.commentIds[0], cid)
  assert.equal(calls[14].data.commentIds[0], cid)
  assert.equal(calls[18].url, '/creator/videos/' + vid + '/comment-watch/items/' + cid + '/retract')
  assert.equal(calls[18].method, 'POST')

  const watchController = fs.readFileSync(
    new URL('../../src/main/java/com/orangecode/tianmu/controller/CommentWatchController.java', import.meta.url),
    'utf8'
  )
  const workspaceController = fs.readFileSync(
    new URL('../../src/main/java/com/orangecode/tianmu/controller/CreatorWorkspaceController.java', import.meta.url),
    'utf8'
  )
  assert.match(watchController, /retract/)

  const expectedMappings = [
    [workspaceController, '@RequestMapping("/creator")', '@GetMapping("/videos")', '/creator/videos', 'GET'],
    [workspaceController, '@RequestMapping("/creator")', '@PatchMapping("/videos/{id}")', `/creator/videos/${vid}`, 'PATCH'],
    [workspaceController, '@RequestMapping("/creator")', '@PutMapping("/videos/{id}/status")', `/creator/videos/${vid}/status`, 'PUT'],
    [workspaceController, '@RequestMapping("/creator")', '@DeleteMapping("/videos/{id}")', `/creator/videos/${vid}`, 'DELETE'],
    [workspaceController, '@RequestMapping("/creator")', '@GetMapping("/feedback")', '/creator/feedback', 'GET'],
    [workspaceController, '@RequestMapping("/creator")', '@DeleteMapping("/feedback/{source}/{id}")', `/creator/feedback/COMMENT/${cid}`, 'DELETE'],
    [watchController, '@RequestMapping("/creator")', '@PostMapping("/comments/{commentId}/reply")', `/creator/comments/${cid}/reply`, 'POST'],
    [watchController, '@RequestMapping("/creator")', '@GetMapping("/comment-watch/videos")', '/creator/comment-watch/videos', 'GET'],
    [watchController, '@RequestMapping("/creator")', '@GetMapping("/videos/{videoId}/comment-watch")', `/creator/videos/${vid}/comment-watch`, 'GET'],
    [watchController, '@RequestMapping("/creator")', '@PutMapping("/videos/{videoId}/comment-watch")', `/creator/videos/${vid}/comment-watch`, 'PUT'],
    [watchController, '@RequestMapping("/creator")', '@PostMapping("/videos/{videoId}/comment-watch/{commentId}/approve")', `/creator/videos/${vid}/comment-watch/${cid}/approve`, 'POST'],
    [watchController, '@RequestMapping("/creator")', '@PostMapping("/videos/{videoId}/comment-watch/{commentId}/dismiss")', `/creator/videos/${vid}/comment-watch/${cid}/dismiss`, 'POST'],
    [watchController, '@RequestMapping("/creator")', '@PostMapping("/videos/{videoId}/comment-watch/batch-approve")', `/creator/videos/${vid}/comment-watch/batch-approve`, 'POST'],
    [watchController, '@RequestMapping("/creator")', '@PostMapping("/videos/{videoId}/comment-watch/batch-dismiss")', `/creator/videos/${vid}/comment-watch/batch-dismiss`, 'POST'],
    [watchController, '@RequestMapping("/creator")', '@PostMapping("/videos/{videoId}/comment-watch/batch-undo")', `/creator/videos/${vid}/comment-watch/batch-undo`, 'POST'],
    [watchController, '@RequestMapping("/creator")', '@GetMapping("/videos/{videoId}/comment-watch/pending-impact")', `/creator/videos/${vid}/comment-watch/pending-impact`, 'GET'],
    [watchController, '@RequestMapping("/creator")', '@PostMapping("/videos/{videoId}/comment-watch/stop")', `/creator/videos/${vid}/comment-watch/stop`, 'POST'],
    [watchController, '@RequestMapping("/creator")', '@PostMapping("/videos/{videoId}/comment-watch/items/{commentId}/retry")', `/creator/videos/${vid}/comment-watch/items/${cid}/retry`, 'POST'],
    [watchController, '@RequestMapping("/creator")', '@PostMapping("/videos/{videoId}/comment-watch/items/{commentId}/retract")', `/creator/videos/${vid}/comment-watch/items/${cid}/retract`, 'POST'],
    [watchController, '@RequestMapping("/creator")', '@GetMapping("/videos/{videoId}/comment-watch/items/{commentId}/delivery")', `/creator/videos/${vid}/comment-watch/items/${cid}/delivery`, 'GET'],
  ]

  expectedMappings.forEach(([controllerSrc, baseMapping, annotation, expectedUrl, expectedMethod], index) => {
    assert.ok(controllerSrc.includes(baseMapping), `Missing base mapping ${baseMapping}`)
    assert.ok(controllerSrc.includes(annotation), `Missing controller mapping ${annotation}`)
    assert.equal(calls[index].url, expectedUrl)
    assert.equal(calls[index].method, expectedMethod)
  })

  assert.equal(api.formatDurationLabel(768), '12:48')
  assert.equal(api.formatRemainingHours('2026-12-19T12:00:00Z', Date.parse('2026-12-18T18:00:00Z')), '18h')

  // Verify PR2 batchDismissCommentWatch object payload forms
  await api.batchDismissCommentWatch(vid, { dismissChatAll: true }, opts)
  assert.deepEqual(calls.at(-1).data, { dismissChatAll: true })
  assert.equal('commentIds' in calls.at(-1).data, false)

  await api.batchDismissCommentWatch(vid, { commentIds: [cid], dismissChatAll: false }, opts)
  assert.deepEqual(calls.at(-1).data, { commentIds: [cid], dismissChatAll: false })
})

test('single reply receipts follow the server result and never retract a pending, closed or stale reply', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  const originalTimer = globalThis.setInterval
  const originalNow = Date.now
  const hidden = Object.getOwnPropertyDescriptor(document, 'hidden')
  let tick, app, now = originalNow()
  Date.now = () => now
  Object.defineProperty(document, 'hidden', { configurable: true, value: false })
  globalThis.setInterval = (cb, ms) => {
    if (ms === 1000) tick = cb
    return undefined
  }
  try {
    const video = Vue.ref('10')
    const cid = '9007199254740993'
    const calls = []
    const result = { state: 'APPROVED', commentId: cid, replyId: '20270102000000123', approvedText: '最终发出的正文' }
    let getResult = () => ({ data: { ...result } })
    let failRetract = true
    const api = loadApiModule(async (cfg) => {
      calls.push(cfg)
      if (cfg.url.endsWith('/delivery')) return getResult()
      if (cfg.url.endsWith('/retract')) {
        if (failRetract) throw new Error('撤回失败')
        return { data: { state: 'RETRACTED', commentId: cid } }
      }
      if (cfg.method === 'POST') return { data: true }
      return { data: {
        available: true, published: true, state: 'ACTIVE', videoTitle: '测试作品', activeTab: 'draft',
        counts: { draft: 1 }, activeBatches: [], page: 1,
        items: [{ commentId: cid, state: 'REVIEW', content: '原评论', draft: '发送前的草稿', authorNickname: '一碗冰' }],
      } }
    })
    const user = Vue.reactive({ isLogin: true, user: { userId: '1' } })
    const page = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue, 'vue-router': { useRouter: () => ({ replace: () => Promise.resolve() }) },
      '@/store/user': { useUserStore: () => user }, '@/api/commentWatch': api,
    })
    app = Vue.createApp({ render: () => Vue.h(page, { videoId: video.value }) })
    app.mount(root)
    await flushUi()
    const send = async () => {
      root.querySelector('.comment-row .btn-primary').click()
      await flushUi()
      assert.match(root.querySelector('.toast-delivery').textContent, /正在回复 一碗冰/)
      assert.equal(root.querySelector('.receipt-retract'), null)
    }
    const poll = async () => { now += 5000; tick(); await flushUi() }
    await send()
    await poll()
    assert.ok(calls.some((cfg) => cfg.url === `/creator/videos/10/comment-watch/items/${cid}/delivery`))
    assert.equal(root.querySelector('.receipt-retract'), null, 'replyId can exist before delivery')
    result.state = 'SENT'
    await poll()
    const button = root.querySelector('.receipt-retract')
    assert.match(button.textContent, /撤回回复/)
    button.click()
    await flushUi()
    assert.match(root.querySelector('[role="dialog"]').textContent, /一碗冰/)
    assert.equal(root.querySelector('.retract-reply-preview').textContent, result.approvedText)
    assert.equal(document.activeElement.textContent.trim(), '保留回复')
    document.activeElement.click()
    await flushUi()
    assert.equal(calls.filter((c) => c.url.endsWith('/retract')).length, 0)
    assert.equal(document.activeElement, button)
    button.click()
    await flushUi()
    const confirm = root.querySelector('[role="dialog"] .btn-danger-outline')
    confirm.click()
    await flushUi()
    assert.ok(root.querySelector('[role="dialog"] [role="alert"]'))
    failRetract = false
    confirm.click()
    await flushUi()
    assert.equal(root.querySelector('.receipt-retract'), null)
    assert.equal(root.querySelector('[role="dialog"]'), null)
    assert.match(root.querySelector('.toast-receipt').textContent, /已撤回回复/)
    assert.equal(calls.filter((c) => c.url === `/creator/videos/10/comment-watch/items/${cid}/retract`).length, 2)

    result.state = 'FAILED'
    await send()
    await poll()
    assert.match(root.querySelector('.toast-delivery').textContent, /失败/)
    assert.equal(root.querySelector('.receipt-retract'), null)
    let resolveStatus
    getResult = () => new Promise((resolve) => { resolveStatus = resolve })
    await send()
    await poll()
    root.querySelector('.toast-delivery button[aria-label="关闭通知"]').click()
    resolveStatus({ data: { ...result, state: 'SENT' } })
    await flushUi()
    assert.equal(root.querySelector('.toast-delivery'), null)
    await send()
    await poll()
    video.value = '20'
    await flushUi()
    resolveStatus({ data: { ...result, state: 'SENT' } })
    await flushUi()
    assert.equal(root.querySelector('.toast-delivery'), null)
    assert.ok(calls.filter((c) => c.url.endsWith('/delivery')).at(-1).signal.aborted)
  } finally {
    app?.unmount()
    Date.now = originalNow
    globalThis.setInterval = originalTimer
    if (hidden) Object.defineProperty(document, 'hidden', hidden)
    else delete document.hidden
    env.restore()
  }
})

test('retract reply modal confirms deletion and history row removes the action after retraction', async () => {
  const env = installDomEnv()
  let app = null
  try {
    const modal = loadVueSfc('../src/views/platform/children/components/WatchWorkbenchModals.vue')
    const row = loadVueSfc('../src/views/platform/children/components/WatchCommentRow.vue', {
      '@/api/commentWatch': { formatWatchTime: () => '刚刚' },
    })
    const state = Vue.reactive({ state: 'SENT' })
    let confirms = 0
    let retractedItem = null
    const root = document.getElementById('root')
    app = Vue.createApp({
      render: () => Vue.h('div', [
        Vue.h(modal, {
          retractOpen: true,
          retractReplyText: '谢谢你的建议',
          onConfirmRetract: () => { confirms += 1 },
        }),
        Vue.h(row, {
          queue: 'history',
          item: {
            commentId: '8101', content: '观众原评论', authorNickname: '观众', createdAt: '2027-01-02T10:00:00Z',
            get state() { return state.state }, replyId: '18101', approvedText: '谢谢你的建议', playerReplied: false,
          },
          onRetract: (item) => { retractedItem = item },
        }),
      ]),
    })
    app.mount(root)
    await flushUi()
    assert.match(root.querySelector('[role="dialog"]').textContent, /观众的原评论和其他回复会保留/)
    assert.match(root.querySelector('[role="dialog"]').textContent, /这条回复和下方跟帖将被删除，无法恢复/)
    root.querySelector('[role="dialog"] .btn-danger-outline').click()
    await flushUi()
    assert.equal(confirms, 1)
    const deleteButton = [...root.querySelectorAll('.history-retract-btn')].find((button) => button.textContent.trim() === '撤回回复')
    assert.ok(deleteButton)
    deleteButton.click()
    await flushUi()
    assert.equal(retractedItem.commentId, '8101')
    state.state = 'RETRACTED'
    await flushUi()
    assert.equal(root.querySelector('.history-retract-btn'), null)
    assert.match(root.querySelector('.comment-row').textContent, /已撤回/)
  } finally {
    app?.unmount()
    env.restore()
  }
})

test('CommentManagePortal supports underline tabs, floating video picker, AbortController cancellation, quick reply, delete confirmation, and AI Watch Center cards', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  let onWatchUpdatedL460 = null
  try {
    const requests = []
    let watchUpdatedCount = 0
    onWatchUpdatedL460 = () => { watchUpdatedCount += 1 }
    window.addEventListener('echoframe:watch-updated', onWatchUpdatedL460)

    let commentsFixture = [
      {
        itemId: '9001',
        videoId: '2001',
        title: '旗舰降噪耳机 30 天真实横评',
        content: '地铁降噪对比到底有没有虚标？',
        nickname: '阿哲同学',
        createdAt: '2026-12-18T06:22:00Z',
        authorReplyText: null,
        watchState: 'ACTIVE',
        watchItemState: 'REVIEW',
        watchCategory: 'MANUAL',
      },
      {
        itemId: '9002',
        videoId: '2002',
        title: '去年桌面音频设备盘点',
        content: '这款电容麦今年还推荐入手吗？',
        nickname: '路过观众',
        createdAt: '2026-12-17T12:11:00Z',
        authorReplyText: '今年依然值得入手',
        watchState: 'NONE',
        watchItemState: null,
        watchCategory: null,
      },
    ]

    let pendingFeedbackDeferred = null
    const api = loadApiModule((cfg) => {
      requests.push(cfg)
      if (cfg.url === '/creator/comment-watch/videos') {
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            admin: false,
            summary: {
              activeVideoCount: 1,
              totalPendingCount: 6,
              totalFailedCount: 1,
              totalManualCount: 2,
              totalDraftCount: 3,
            },
            items: [
              {
                videoId: '2001',
                title: '旗舰降噪耳机 30 天真实横评',
                coverUrl: '/covers/v2001.jpg',
                durationSeconds: 768,
                watchState: 'ACTIVE',
                watchEndsAt: new Date(Date.now() + 18 * 3600000).toISOString(),
                failedCount: 1,
                manualCount: 2,
                draftCount: 3,
              },
              {
                videoId: '2003',
                title: '周末随拍 Vlog',
                coverUrl: '',
                durationSeconds: 370,
                watchState: 'ACTIVE',
                watchEndsAt: new Date(Date.now() + 40 * 3600000).toISOString(),
                failedCount: 0,
                manualCount: 0,
                draftCount: 0,
              },
            ],
          },
        })
      }
      if (cfg.url === '/creator/videos') {
        return Promise.resolve({
          code: 200,
          data: {
            items: [
              { videoId: '2001', title: '旗舰降噪耳机 30 天真实横评', coverUrl: '/covers/v2001.jpg', status: 2, watchState: 'ACTIVE' },
              { videoId: '2002', title: '去年桌面音频设备盘点', coverUrl: '/covers/v2002.jpg', status: 2, watchState: 'NONE' },
            ],
            hasMore: false,
          },
        })
      }
      if (cfg.url === '/creator/feedback' && cfg.method === 'GET') {
        if (pendingFeedbackDeferred) {
          const def = pendingFeedbackDeferred
          pendingFeedbackDeferred = null
          def.signal = cfg.signal
          return def.promise
        }
        const filtered = commentsFixture.filter((c) => {
          if (cfg.params.videoId && c.videoId !== cfg.params.videoId) return false
          if (cfg.params.replyStatus === 'replied' && !c.authorReplyText) return false
          if (cfg.params.keyword && !c.content.includes(cfg.params.keyword) && !c.nickname.includes(cfg.params.keyword)) return false
          return true
        })
        return Promise.resolve({ code: 200, data: { items: filtered, hasMore: false } })
      }
      if (cfg.url === '/creator/comments/9001/reply' && cfg.method === 'POST') {
        commentsFixture[0].authorReplyText = cfg.data.content
        return Promise.resolve({
          code: 200,
          data: { replyId: '9901', commentId: '9001', videoId: '2001', content: cfg.data.content },
        })
      }
      if (cfg.url === '/creator/videos/2002/comment-watch' && cfg.method === 'PUT') {
        commentsFixture[1].watchState = 'ACTIVE'
        return Promise.resolve({ code: 200, data: true })
      }
      if (cfg.url === '/creator/feedback/COMMENT/9002' && cfg.method === 'DELETE') {
        commentsFixture = commentsFixture.filter((c) => c.itemId !== '9002')
        return Promise.resolve({ code: 200, data: true })
      }
      return Promise.resolve({ code: 200, data: {} })
    })

    const userState = Vue.reactive({ isLogin: true, user: { userId: '101' } })
    const CommentManagePortal = loadVueSfc('../src/views/platform/children/CommentManagePortal.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      'element-plus': { ElMessage: { success() {}, error() {} } },
      '@/store/user': { useUserStore: () => userState },
      '@/lib/media': { mediaUrl: (v) => `https://cdn.local${v}` },
      '@/api/commentWatch': api,
    })

    const router = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/platform/comment', name: 'CommentManage', component: CommentManagePortal },
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: { render: () => Vue.h('div', 'wb') } },
        { path: '/platform/manuscripts', component: { render: () => Vue.h('div', 'ms') } },
      ],
    })
    await router.push('/platform/comment')
    await router.isReady()

    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(router)
    const root = document.getElementById('root')
    app.mount(root)
    await flushUi()

    // Reminder bar & tabs
    assert.match(root.querySelector('.watch-reminder-bar').textContent, /1 条视频值守中/)
    assert.match(root.querySelector('.watch-reminder-bar').textContent, /失败 1/)
    assert.match(root.querySelector('.watch-reminder-bar').textContent, /需人工 2/)
    assert.match(root.querySelector('.watch-reminder-bar').textContent, /待确认 3/)
    assert.equal(root.querySelector('.u-tab-badge').textContent.trim(), '6')

    // Author reply box rendered for replied row
    assert.match(root.querySelector('.author-reply-box').textContent, /我回复：今年依然值得入手/)

    // Floating video picker opens, closes on Escape and outside click, and selects video
    const pickerTrigger = root.querySelector('.video-picker-trigger')
    pickerTrigger.click()
    await flushUi()
    assert.ok(root.querySelector('.video-picker-dropdown'))
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushUi()
    assert.equal(root.querySelector('.video-picker-dropdown'), null)

    pickerTrigger.click()
    await flushUi()
    assert.ok(root.querySelector('.video-picker-dropdown'))
    document.body.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    await flushUi()
    assert.equal(root.querySelector('.video-picker-dropdown'), null)

    // Actually select video 2001 from floating video picker -> restores focus & sends videoId filter
    pickerTrigger.click()
    await flushUi()
    const pickerOptions = Array.from(root.querySelectorAll('.video-picker-dropdown .vp-option'))
    const opt2001 = pickerOptions.find((el) => el.textContent.includes('旗舰降噪耳机 30 天真实横评'))
    assert.ok(opt2001, 'video picker must list video 2001 option')
    opt2001.click()
    await flushUi()
    assert.equal(root.querySelector('.video-picker-dropdown'), null)
    assert.equal(document.activeElement, pickerTrigger, 'selecting video option must restore focus to picker trigger')
    assert.ok(
      requests.some((r) => r.url === '/creator/feedback' && r.params?.videoId === '2001'),
      'selecting video 2001 must request /creator/feedback with videoId=2001'
    )
    assert.equal(root.querySelectorAll('tbody tr').length, 1)
    assert.match(root.querySelector('tbody tr').textContent, /阿哲同学/)

    // Reset picker back to 全部视频 before testing AbortController
    pickerTrigger.click()
    await flushUi()
    const optAll = Array.from(root.querySelectorAll('.video-picker-dropdown .vp-option')).find((el) =>
      el.textContent.includes('全部视频')
    )
    assert.ok(optAll)
    optAll.click()
    await flushUi()
    assert.equal(root.querySelectorAll('tbody tr').length, 2)

    // Test AbortController on rapid filter switch
    let staleRef = {}
    staleRef.promise = new Promise((resolve) => { staleRef.resolve = resolve })
    pendingFeedbackDeferred = staleRef

    const unrepliedBtn = Array.from(root.querySelectorAll('.seg-btn')).find((b) => b.textContent.trim() === '未回复')
    unrepliedBtn.click()
    await Vue.nextTick()
    assert.ok(staleRef.signal, 'First filter switch should pass AbortSignal')
    assert.equal(staleRef.signal.aborted, false)

    const allBtn = Array.from(root.querySelectorAll('.seg-btn')).find((b) => b.textContent.trim() === '全部')
    allBtn.click()
    assert.equal(staleRef.signal.aborted, true, 'Switching filter must abort stale in-flight request')
    staleRef.resolve({ code: 200, data: { items: [], hasMore: false } })
    await flushUi()
    assert.equal(root.querySelectorAll('tbody tr').length, 2)

    // Inline quick-reply + bordered cancel + send
    const firstRowButtons = Array.from(root.querySelectorAll('tbody tr')[0].querySelectorAll('button'))
    firstRowButtons.find((b) => b.textContent.trim() === '回复').click()
    await flushUi()
    const cancelReplyBtn = root.querySelector('button[aria-label="取消回复"]')
    assert.ok(cancelReplyBtn)
    const quickInput = root.querySelector('.quick-reply-input')
    quickInput.value = '实测曲线没有任何虚标'
    quickInput.dispatchEvent(new Event('input'))
    await flushUi()
    root.querySelector('.inline-quick-reply .btn-primary').click()
    await flushUi()
    assert.ok(requests.some((r) => r.url === '/creator/comments/9001/reply' && r.data.content === '实测曲线没有任何虚标'))
    assert.ok(watchUpdatedCount >= 1)

    // Enable watch on NONE row
    const secondRowEnable = Array.from(root.querySelectorAll('tbody tr')[1].querySelectorAll('button')).find(
      (b) => b.textContent.trim() === '开启值守'
    )
    assert.ok(secondRowEnable)
    secondRowEnable.click()
    await flushUi()
    assert.ok(requests.some((r) => r.url === '/creator/videos/2002/comment-watch' && r.method === 'PUT' && r.data.enabled === true))

    // Secondary delete confirmation modal with nickname + excerpt
    const delButtons = root.querySelectorAll('button[aria-label="删除评论"]')
    delButtons[1].click()
    await flushUi()
    const modalText = root.querySelector('.modal-overlay').textContent
    assert.match(modalText, /该评论及其所有回复将被永久删除，无法恢复/)
    assert.match(modalText, /路过观众/)
    assert.match(modalText, /这款电容麦今年还推荐入手吗/)
    Array.from(root.querySelectorAll('.modal-overlay button'))
      .find((b) => b.textContent.trim() === '确认删除')
      .click()
    await flushUi()
    assert.equal(root.querySelectorAll('tbody tr').length, 1)

    // Search -> empty state -> 重置筛选
    const searchInput = root.querySelector('.search-input')
    searchInput.value = '不存在的关键词'
    searchInput.dispatchEvent(new Event('input'))
    root.querySelector('button[aria-label="搜索评论"]').click()
    await flushUi()
    const resetBtn = Array.from(root.querySelectorAll('button')).find((b) => b.textContent.trim() === '重置筛选')
    assert.ok(resetBtn)
    resetBtn.click()
    await flushUi()
    assert.equal(root.querySelectorAll('tbody tr').length, 1)

    // Switch to Tab 2 (AI 值守中心)
    const watchTabBtn = Array.from(root.querySelectorAll('.u-tab')).find((b) => b.textContent.includes('AI 值守中心'))
    watchTabBtn.click()
    await flushUi()
    assert.equal(router.currentRoute.value.query.tab, 'watch')
    const cards = root.querySelectorAll('.video-queue-card')
    assert.equal(cards.length, 2)
    assert.match(cards[0].textContent, /12:48/)
    assert.match(cards[0].textContent, /失败 1/)
    assert.match(cards[0].textContent, /需人工 2/)
    assert.match(cards[0].textContent, /待确认 3/)
    assert.match(cards[1].textContent, /已清空/)
  } finally {
    if (onWatchUpdatedL460) window.removeEventListener('echoframe:watch-updated', onWatchUpdatedL460)
    if (app) app.unmount()
    env.restore()
  }
})

test('CommentManagePortal mounts directly on ?tab=watch and renders compact idle reminder bar when zero videos watched', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  try {
    const api = loadApiModule((cfg) => {
      if (cfg.url === '/creator/comment-watch/videos') {
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            admin: false,
            summary: {
              activeVideoCount: 0,
              totalPendingCount: 0,
              totalFailedCount: 0,
              totalManualCount: 0,
              totalDraftCount: 0,
            },
            items: [],
          },
        })
      }
      if (cfg.url === '/creator/videos') {
        return Promise.resolve({ code: 200, data: { items: [], hasMore: false } })
      }
      return Promise.resolve({ code: 200, data: { items: [], hasMore: false } })
    })

    const userState = Vue.reactive({ isLogin: true, user: { userId: '101' } })
    const CommentManagePortal = loadVueSfc('../src/views/platform/children/CommentManagePortal.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      'element-plus': { ElMessage: { success() {}, error() {} } },
      '@/store/user': { useUserStore: () => userState },
      '@/lib/media': { mediaUrl: (v) => v },
      '@/api/commentWatch': api,
    })

    const router = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/platform/comment', name: 'CommentManage', component: CommentManagePortal },
        { path: '/platform/manuscripts', component: { render: () => Vue.h('div', 'ms') } },
      ],
    })
    await router.push('/platform/comment?tab=watch')
    await router.isReady()

    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(router)
    const root = document.getElementById('root')
    app.mount(root)
    await flushUi()

    assert.match(root.textContent, /暂无开启值守或待处理评论的视频/)
    assert.ok(root.querySelector('a[href="/platform/manuscripts"]'))

    // Switch back to 全部评论 -> idle gray reminder bar linking to /platform/manuscripts
    root.querySelectorAll('.u-tab')[0].click()
    await flushUi()
    const idleBar = root.querySelector('.watch-reminder-idle')
    assert.ok(idleBar)
    assert.ok(idleBar.querySelector('a[href="/platform/manuscripts"]'))
  } finally {
    if (app) app.unmount()
    env.restore()
  }
})

test('CommentWatchPage covers 4 queues, keyboard nav, no batch-send in manual/failed, retry, playerReplied >80-char expand, draft selection/edit/undo retention, anchored popover, multi-batch countdown/skip toasts, history backup undo, and stop-watch pause flow', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  try {
    const calls = []
    let watchState = 'ACTIVE'
    const grace1 = new Date(Date.now() + 8000).toISOString()
    const grace2 = new Date(Date.now() + 9000).toISOString()
    let activeBatches = [
      { batchKey: grace1, graceEndsAt: grace1, commentIds: ['509'], count: 1 },
    ]

    const longPlayerReply =
      '测试统一固定中增益 60% 音量，完整对比表已补在置顶评论里；高码率模式下地铁低频稳噪提升大概 15%，如果平时只是日常语音通话选标准档更省电而且发热更低，非常感谢大家仔细对比支持！'
    assert.ok(longPlayerReply.length > 80)

    let draftFixtures = [
      {
        commentId: '501',
        content: '讲得挺好，通勤干货很实用！',
        state: 'REVIEW',
        category: 'SUGGESTED',
        draft: '谢谢大家认可，后面有新固件我再继续补测！',
        approvedText: null,
        authorNickname: '木木子',
        createdAt: '2026-12-18T06:32:00Z',
        playerReplied: false,
      },
      {
        commentId: '502',
        content: '谢谢分享',
        state: 'REVIEW',
        category: 'THANKS',
        draft: '谢谢你的支持！',
        approvedText: '谢谢老铁支持（撤回后保留改字）',
        authorNickname: '程小北',
        createdAt: '2026-12-18T06:10:00Z',
        playerReplied: false,
      },
      {
        commentId: '503',
        content: '已回过的夸赞评论',
        state: 'REVIEW',
        category: 'SUGGESTED',
        draft: '多谢支持！',
        approvedText: null,
        authorNickname: '阿凯',
        createdAt: '2026-12-18T06:00:00Z',
        playerReplied: true,
        playerReplyText: '播放页已经回复过啦',
        playerReplyAt: '2026-12-18T06:05:00Z',
      },
    ]

    const failedFixtures = [
      {
        commentId: '301',
        content: '地铁实测很真实！',
        state: 'FAILED',
        category: 'SUGGESTED',
        draft: '原草稿',
        approvedText: '谢谢支持，地铁低频最考验降噪！',
        authorNickname: '小周',
        createdAt: '2026-12-18T05:00:00Z',
        playerReplied: false,
        sendAttempts: 3,
        failReason: '发帖服务响应超时 · 已重试 3/3 次',
      },
    ]

    const manualFixtures = [
      {
        commentId: '401',
        content: '超'.repeat(605),
        state: 'REVIEW',
        category: 'MANUAL',
        draft: null,
        approvedText: null,
        authorNickname: '远方发烧友',
        createdAt: '2026-12-18T05:30:00Z',
        playerReplied: false,
      },
      {
        commentId: '402',
        content: '请问播放器增益调到多少？',
        state: 'REVIEW',
        category: 'MANUAL',
        draft: null,
        approvedText: null,
        authorNickname: '阿凯今天买啥',
        createdAt: '2026-12-18T04:35:00Z',
        playerReplied: true,
        playerReplyText: longPlayerReply,
        playerReplyAt: '2026-12-18T05:18:00Z',
      },
    ]

    const historyFixtures = [
      {
        commentId: '601',
        content: '降噪曲线很真实！',
        state: 'SENT',
        category: 'SUGGESTED',
        draft: '谢谢支持！',
        approvedText: '谢谢老铁支持！',
        authorNickname: '小赵',
        createdAt: '2026-12-18T03:12:00Z',
        playerReplied: false,
      },
    ]

    const api = loadApiModule((cfg) => {
      calls.push(cfg)
      if (cfg.url === '/creator/videos/9001/comment-watch' && cfg.method === 'GET') {
        const reqTab = cfg.params.tab
        const activeTab = reqTab === 'auto' ? 'failed' : reqTab
        const list =
          activeTab === 'failed'
            ? failedFixtures
            : activeTab === 'manual'
            ? (cfg.params.hidePlayerReplied ? manualFixtures.filter((x) => !x.playerReplied) : manualFixtures)
            : activeTab === 'draft'
            ? draftFixtures
            : historyFixtures
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            videoTitle: '旗舰降噪耳机 30 天真实横评',
            published: true,
            state: watchState,
            endsAt: new Date(Date.now() + 18 * 3600000).toISOString(),
            nextRunAt: new Date(Date.now() + 300000).toISOString(),
            activeTab,
            counts: {
              failed: failedFixtures.length,
              manual: manualFixtures.length,
              draft: draftFixtures.length,
              history: historyFixtures.length,
              pending: 0,
            },
            activeBatches,
            hasMore: true,
            page: cfg.params.page || 1,
            items: list,
          },
        })
      }
      if (cfg.url === '/creator/videos/9001/comment-watch/items/301/retry' && cfg.method === 'POST') {
        return Promise.resolve({ code: 200, data: { commentId: '301', state: 'APPROVED', replyId: '8801' } })
      }
      if (cfg.url === '/creator/videos/9001/comment-watch/batch-approve' && cfg.method === 'POST') {
        activeBatches = [
          ...activeBatches,
          { batchKey: grace2, graceEndsAt: grace2, commentIds: ['501', '502'], count: 2 },
        ]
        return Promise.resolve({
          code: 200,
          data: {
            queuedCount: 2,
            queuedIds: ['501', '502'],
            graceEndsAt: grace2,
            skippedItems: [
              { commentId: '598', reason: 'DELETED' },
              { commentId: '599', reason: 'PLAYER_REPLIED' },
            ],
          },
        })
      }
      if (cfg.url === '/creator/videos/9001/comment-watch/batch-undo' && cfg.method === 'POST') {
        if (cfg.data.opType === 'approve') {
          activeBatches = activeBatches.filter((b) => b.batchKey !== cfg.data.batchKey)
          return Promise.resolve({ code: 200, data: { revertedCount: 1, alreadySentCount: 0, skippedCount: 0 } })
        }
        return Promise.resolve({ code: 200, data: { revertedCount: cfg.data.commentIds.length, alreadySentCount: 0, skippedCount: 0 } })
      }
      if (cfg.url === '/creator/videos/9001/comment-watch/batch-dismiss' && cfg.method === 'POST') {
        const dGrace = new Date(Date.now() + 9000).toISOString()
        return Promise.resolve({
          code: 200,
          data: { dismissedCount: cfg.data.commentIds.length, dismissedIds: cfg.data.commentIds, batchKey: dGrace, graceEndsAt: dGrace },
        })
      }
      if (cfg.url === '/creator/videos/9001/comment-watch/stop' && cfg.method === 'POST') {
        watchState = 'PAUSED'
        return Promise.resolve({
          code: 200,
          data: { state: 'PAUSED', preservedPendingCount: 6, activeBatchCount: activeBatches.length },
        })
      }
      return Promise.resolve({ code: 200, data: true })
    })

    const userState = Vue.reactive({ isLogin: true, user: { userId: '101' } })
    const CommentWatchPage = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      '@/store/user': { useUserStore: () => userState },
      '@/api/commentWatch': api,
    })

    const router = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/platform/comment', name: 'CommentManage', component: { render: () => Vue.h('div', 'portal') } },
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: CommentWatchPage, props: true },
      ],
    })
    await router.push('/platform/comment-watch/9001')
    await router.isReady()

    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(router)
    const root = document.getElementById('root')
    app.mount(root)
    await flushUi()

    // 1. Smart landing tab=auto -> landed on 'failed'
    assert.equal(calls[0].params.tab, 'auto')
    const queueBtns = Array.from(root.querySelectorAll('.queue-btn'))
    assert.equal(queueBtns.length, 4)
    assert.equal(queueBtns[0].getAttribute('aria-pressed'), 'true')
    assert.match(root.querySelector('.wb-command-bar').textContent, /仅支持单条修改重发或忽略（不含批量发送）/)
    assert.equal(
      Array.from(root.querySelectorAll('.wb-command-bar button')).some((b) => b.textContent.includes('批量发送')),
      false
    )
    assert.match(root.querySelector('.fail-reason-strip').textContent, /发帖服务响应超时/)

    // Retry failed item
    const retryInput = root.querySelector('.reply-input')
    retryInput.value = '改字后重新发送的正文'
    retryInput.dispatchEvent(new Event('input'))
    await flushUi()
    Array.from(root.querySelectorAll('.comment-row button'))
      .find((b) => b.textContent.trim() === '重新发送')
      .click()
    await flushUi()
    assert.ok(
      calls.some(
        (c) =>
          c.url === '/creator/videos/9001/comment-watch/items/301/retry' &&
          c.data.text === '改字后重新发送的正文'
      )
    )

    // 2. Right-arrow keyboard navigation switches from 'failed' (0) -> 'manual' (1)
    queueBtns[0].dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', bubbles: true }))
    await flushUi()
    assert.equal(root.querySelectorAll('.queue-btn')[1].getAttribute('aria-pressed'), 'true')

    // Manual queue checks: NO batch-send, clear-chat disabled when chat=0, >600 char tag, legacy NULL tag, playerReplied gray-out & >80 char collapse/expand
    const manualCmdText = root.querySelector('.wb-command-bar').textContent
    assert.equal(manualCmdText.includes('批量发送'), false)
    assert.match(manualCmdText, /清闲聊 \(0\)/)
    const zeroClearChatBtn = Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) =>
      b.textContent.includes('清闲聊')
    )
    assert.ok(zeroClearChatBtn)
    assert.equal(zeroClearChatBtn.disabled, true)
    assert.match(root.textContent, /超长评 \(>600字\)/)
    assert.match(root.textContent, /历史人工/)

    const grayRow = root.querySelector('.comment-row.grayed-out')
    assert.ok(grayRow, 'playerReplied row must stay in-place grayed out')
    assert.match(grayRow.textContent, /播放页已回/)
    assert.equal(grayRow.querySelector('input[type="checkbox"]').disabled, true)
    assert.equal(grayRow.querySelector('.reply-input').disabled, true)
    for (const btn of grayRow.querySelectorAll('.reply-inline-bar button')) {
      assert.equal(btn.disabled, true)
    }

    const expandBtn = grayRow.querySelector('.expand-reply-btn')
    assert.ok(expandBtn, 'Long >80-char playerReplyText must show bordered expand button')
    assert.equal(expandBtn.getAttribute('aria-expanded'), 'false')
    assert.ok(grayRow.querySelector('.player-reply-box').textContent.includes('…'))
    expandBtn.click()
    await flushUi()
    assert.equal(expandBtn.getAttribute('aria-expanded'), 'true')
    assert.ok(grayRow.querySelector('.player-reply-box').textContent.includes('发热更低'))

    // Select single selectable manual row -> header checkbox becomes false (1 of 1 selectable -> checked! Let's check)
    const manualRowCheck = root.querySelectorAll('.comment-row')[0].querySelector('input[type="checkbox"]')
    manualRowCheck.checked = true
    manualRowCheck.dispatchEvent(new Event('change'))
    await flushUi()
    assert.equal(root.querySelector('.wb-command-bar input[type="checkbox"]').checked, true)

    // Dismiss selected manual item -> triggers batch-dismiss + dismiss undo toast
    Array.from(root.querySelectorAll('.wb-command-bar button'))
      .find((b) => b.textContent.includes('忽略 (1)'))
      .click()
    await flushUi()
    assert.ok(calls.some((c) => c.url === '/creator/videos/9001/comment-watch/batch-dismiss'))
    const dismissToast = Array.from(root.querySelectorAll('.wb-toast-stack .toast-card')).find((t) =>
      t.textContent.includes('已忽略')
    )
    assert.ok(dismissToast)
    Array.from(dismissToast.querySelectorAll('button'))
      .find((b) => b.textContent.trim() === '撤销')
      .click()
    await flushUi()
    assert.ok(
      calls.some(
        (c) =>
          c.url === '/creator/videos/9001/comment-watch/batch-undo' &&
          c.data.opType === 'dismiss' &&
          typeof c.data.batchKey === 'string' &&
          c.data.batchKey.length > 0
      )
    )

    // 3. Switch via ArrowRight from 'manual' (1) -> 'draft' (2)
    root.querySelectorAll('.queue-btn')[1].dispatchEvent(
      new KeyboardEvent('keydown', { key: 'ArrowRight', bubbles: true })
    )
    await flushUi()
    assert.equal(root.querySelectorAll('.queue-btn')[2].getAttribute('aria-pressed'), 'true')

    // Draft queue: ALL UNCHECKED by default on load!
    const draftRows = root.querySelectorAll('.comment-row')
    assert.equal(draftRows.length, 3)
    for (const r of draftRows) {
      assert.equal(r.querySelector('input[type="checkbox"]').checked, false)
    }
    assert.match(root.querySelector('.wb-command-bar').textContent, /0 \/ 20/)

    // Source labels: AI 拟稿 & 内置规则; row 2 preserves approvedText + 已改字 tag from previous undo!
    assert.match(draftRows[0].textContent, /AI 拟稿/)
    assert.match(draftRows[1].textContent, /内置规则/)
    assert.match(draftRows[1].textContent, /已改字/)
    assert.equal(draftRows[1].querySelector('.reply-input').value, '谢谢老铁支持（撤回后保留改字）')

    // Editing row 0 automatically checks its checkbox (and makes header indeterminate: 1 of 2 selectable)
    const row0Input = draftRows[0].querySelector('.reply-input')
    row0Input.value = '谢谢认可，新固件马上补测！'
    row0Input.dispatchEvent(new Event('input'))
    await flushUi()
    const row0Cb = draftRows[0].querySelector('input[type="checkbox"]')
    assert.equal(row0Cb.checked, true, 'Modifying text must auto-check the row')
    assert.match(draftRows[0].textContent, /已改字/)
    assert.equal(root.querySelector('.wb-command-bar input[type="checkbox"]').indeterminate, true)

    // User explicitly unchecks row 0 -> stays unchecked even on further input
    row0Cb.checked = false
    row0Cb.dispatchEvent(new Event('change'))
    await flushUi()
    assert.equal(row0Cb.checked, false)
    row0Input.value = '谢谢认可，新固件本周补测！'
    row0Input.dispatchEvent(new Event('input'))
    await flushUi()
    assert.equal(row0Cb.checked, false, 'Explicit user uncheck must be respected')

    // Click 全选本页 -> selects only the 2 non-playerReplied rows (skips grayed-out row 2!)
    const selectAllDraftsCb = root.querySelector('.wb-command-bar input[type="checkbox"]')
    selectAllDraftsCb.checked = true
    selectAllDraftsCb.dispatchEvent(new Event('change'))
    await flushUi()
    assert.match(root.querySelector('.wb-command-bar').textContent, /2 \/ 20/)
    assert.equal(draftRows[2].querySelector('input[type="checkbox"]').checked, false)

    // Pagination resets selection across pages
    Array.from(root.querySelectorAll('.wb-pagination button'))
      .find((b) => b.textContent.trim() === '下一页')
      .click()
    await flushUi()
    assert.match(root.querySelector('.wb-command-bar').textContent, /0 \/ 20/)

    // Select all on current page and open anchored batch confirm popover
    const selectAllAgain = root.querySelector('.wb-command-bar input[type="checkbox"]')
    selectAllAgain.checked = true
    selectAllAgain.dispatchEvent(new Event('change'))
    await flushUi()

    const batchSendBtn = Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) =>
      b.textContent.includes('批量发送 (2)')
    )
    batchSendBtn.click()
    await flushUi()
    let pop = root.querySelector('.confirm-popover')
    assert.ok(pop)
    assert.match(pop.textContent, /确认发出 2 条回复？/)
    assert.match(pop.textContent, /含已修改/)

    // Escape closes popover
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushUi()
    assert.equal(root.querySelector('.confirm-popover'), null)

    // Re-open and confirm batch send
    batchSendBtn.click()
    await flushUi()
    pop = root.querySelector('.confirm-popover')
    Array.from(pop.querySelectorAll('button'))
      .find((b) => b.textContent.trim() === '确认发送')
      .click()
    await flushUi()

    assert.ok(calls.some((c) => c.url === '/creator/videos/9001/comment-watch/batch-approve'))

    // Bottom-right toast stack shows 2 active 10s batch countdown toasts + partial-skip receipt toast!
    const stackText = root.querySelector('.wb-toast-stack').textContent
    assert.match(stackText, /第 1 批（1 条）/)
    assert.match(stackText, /第 2 批（2 条）/)
    assert.match(stackText, /已排队 2 条，跳过 2 条（已删 1 · 播放页已回 1）/)

    // Close batch 1 toast via × button -> batch 1 toast disappears from bottom-right, but remains in 已处理 backup undo!
    const batch1Toast = Array.from(root.querySelectorAll('.wb-toast-stack .toast-undo')).find((t) =>
      t.textContent.includes('第 1 批')
    )
    batch1Toast.querySelector('button[aria-label="关闭通知"]').click()
    await flushUi()
    assert.equal(root.querySelector('.wb-toast-stack').textContent.includes('第 1 批'), false)
    assert.equal(root.querySelector('.wb-toast-stack').textContent.includes('第 2 批'), true)

    // 4. Switch to 'history' tab -> batch 2 toast persists across tab switch, AND both batch 1 & batch 2 appear in top backup undo banner!
    root.querySelectorAll('.queue-btn')[3].click()
    await flushUi()
    assert.equal(root.querySelector('.wb-toast-stack').textContent.includes('第 2 批'), true)
    const graceBanner = root.querySelector('.history-grace-banner')
    assert.ok(graceBanner)
    assert.match(graceBanner.textContent, /10 秒倒计时发帖队列/)
    assert.match(graceBanner.textContent, /第 1 批/)
    assert.match(graceBanner.textContent, /第 2 批/)

    // Undo batch 1 from 已处理 top backup undo banner
    Array.from(graceBanner.querySelectorAll('button'))
      .find((b) => b.textContent.trim() === '撤销发送')
      .click()
    await flushUi()
    assert.ok(
      calls.some(
        (c) =>
          c.url === '/creator/videos/9001/comment-watch/batch-undo' &&
          c.data.opType === 'approve' &&
          c.data.commentIds.includes('509') &&
          typeof c.data.batchKey === 'string' &&
          c.data.batchKey.length > 0
      )
    )

    // 5. Stop Watch modal & PAUSED flow
    const stopBtn = Array.from(root.querySelectorAll('.wb-top-actions button')).find(
      (b) => b.textContent.trim() === '停止值守'
    )
    stopBtn.click()
    await flushUi()
    const stopModal = root.querySelector('.modal-overlay')
    assert.ok(stopModal)
    assert.match(stopModal.textContent, /停止值守？当前仍有 6 条未处理待办/)
    Array.from(stopModal.querySelectorAll('button'))
      .find((b) => b.textContent.trim() === '确认停止值守')
      .click()
    await flushUi()

    assert.ok(calls.some((c) => c.url === '/creator/videos/9001/comment-watch/stop' && c.method === 'POST'))
    assert.match(root.querySelector('.wb-breadcrumb-bar').textContent, /已暂停值守/)
    assert.match(root.querySelector('.wb-top-actions').textContent, /重新开启/)
    assert.match(root.querySelector('.stopped-banner-strip').textContent, /重新开启值守/)

    // Resume watch from slim top notice banner
    watchState = 'ACTIVE'
    Array.from(root.querySelectorAll('.stopped-banner-strip button'))
      .find((b) => b.textContent.trim() === '重新开启值守')
      .click()
    await flushUi()
    assert.ok(calls.some((c) => c.url === '/creator/videos/9001/comment-watch' && c.method === 'PUT' && c.data.enabled === true))
    assert.match(root.querySelector('.wb-breadcrumb-bar').textContent, /值守中 · 18h/)

    // Left-arrow keyboard navigation wraps from 'history' (3) -> 'draft' (2)
    root.querySelectorAll('.queue-btn')[3].dispatchEvent(
      new KeyboardEvent('keydown', { key: 'ArrowLeft', bubbles: true })
    )
    await flushUi()
    assert.equal(root.querySelectorAll('.queue-btn')[2].getAttribute('aria-pressed'), 'true')

    // Back button navigates to /platform/comment?tab=watch
    root.querySelector('button[title="返回 AI 值守中心"]').click()
    await flushUi()
    assert.equal(router.currentRoute.value.path, '/platform/comment')
    assert.equal(router.currentRoute.value.query.tab, 'watch')
  } finally {
    if (app) app.unmount()
    env.restore()
  }
})

test('CommentManagePortal renders watchPrimaryReason badges for REVIEW/MANUAL and 自动过滤 for DISMISSED fast-path items', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  try {
    const portalRows = [
      {
        itemId: '9101',
        videoId: '2001',
        title: '测试视频 A',
        content: '加我微信领取资料',
        nickname: '用户1',
        createdAt: '2026-12-18T08:00:00Z',
        authorReplyText: null,
        watchState: 'ACTIVE',
        watchItemState: 'REVIEW',
        watchCategory: 'MANUAL',
        watchPrimaryReason: 'SAFETY',
      },
      {
        itemId: '9102',
        videoId: '2001',
        title: '测试视频 A',
        content: '价格是不是虚标了',
        nickname: '用户2',
        createdAt: '2026-12-18T08:01:00Z',
        authorReplyText: null,
        watchState: 'ACTIVE',
        watchItemState: 'REVIEW',
        watchCategory: 'MANUAL',
        watchPrimaryReason: 'NEGATIVE',
      },
      {
        itemId: '9103',
        videoId: '2001',
        title: '测试视频 A',
        content: '请问续航几小时？',
        nickname: '用户3',
        createdAt: '2026-12-18T08:02:00Z',
        authorReplyText: null,
        watchState: 'ACTIVE',
        watchItemState: 'REVIEW',
        watchCategory: 'MANUAL',
        watchPrimaryReason: 'QUESTION',
      },
      {
        itemId: '9104',
        videoId: '2001',
        title: '测试视频 A',
        content: '前排打卡留名',
        nickname: '用户4',
        createdAt: '2026-12-18T08:03:00Z',
        authorReplyText: null,
        watchState: 'ACTIVE',
        watchItemState: 'REVIEW',
        watchCategory: 'MANUAL',
        watchPrimaryReason: 'CHAT',
      },
      {
        itemId: '9105',
        videoId: '2001',
        title: '测试视频 A',
        content: '模型超时未判定评论',
        nickname: '用户5',
        createdAt: '2026-12-18T08:04:00Z',
        authorReplyText: null,
        watchState: 'ACTIVE',
        watchItemState: 'REVIEW',
        watchCategory: 'MANUAL',
        watchPrimaryReason: 'UNDECIDED',
      },
      {
        itemId: '9106',
        videoId: '2001',
        title: '测试视频 A',
        content: '@小明 快来看',
        nickname: '用户6',
        createdAt: '2026-12-18T08:05:00Z',
        authorReplyText: null,
        watchState: 'ACTIVE',
        watchItemState: 'DISMISSED',
        watchCategory: 'MANUAL',
        watchPrimaryReason: 'AUTO_AT_CHAT',
      },
      {
        itemId: '9107',
        videoId: '2001',
        title: '测试视频 A',
        content: '已三连',
        nickname: '用户7',
        createdAt: '2026-12-18T08:06:00Z',
        authorReplyText: null,
        watchState: 'ACTIVE',
        watchItemState: 'DISMISSED',
        watchCategory: 'THANKS',
        watchPrimaryReason: 'FAST_PRAISE_IGNORE',
      },
    ]

    const api = loadApiModule((cfg) => {
      if (cfg.url === '/creator/comment-watch/videos') {
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            admin: false,
            summary: {
              activeVideoCount: 1,
              totalPendingCount: 5,
              totalFailedCount: 0,
              totalManualCount: 5,
              totalDraftCount: 0,
            },
            items: [],
          },
        })
      }
      if (cfg.url === '/creator/videos') {
        return Promise.resolve({ code: 200, data: { items: [], hasMore: false } })
      }
      if (cfg.url === '/creator/feedback') {
        return Promise.resolve({ code: 200, data: { items: portalRows, hasMore: false } })
      }
      return Promise.resolve({ code: 200, data: {} })
    })

    const userState = Vue.reactive({ isLogin: true, user: { userId: '101' } })
    const CommentManagePortal = loadVueSfc('../src/views/platform/children/CommentManagePortal.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      'element-plus': { ElMessage: { success() {}, error() {} } },
      '@/store/user': { useUserStore: () => userState },
      '@/lib/media': { mediaUrl: (v) => v },
      '@/api/commentWatch': api,
    })

    const router = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/platform/comment', name: 'CommentManage', component: CommentManagePortal },
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: { render: () => Vue.h('div', 'wb') } },
        { path: '/platform/manuscripts', component: { render: () => Vue.h('div', 'ms') } },
      ],
    })
    await router.push('/platform/comment')
    await router.isReady()

    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(router)
    const root = document.getElementById('root')
    app.mount(root)
    await flushUi()

    const trList = Array.from(root.querySelectorAll('tbody tr'))
    assert.equal(trList.length, 7)

    const expectedBadges = [
      ['tag-red', '安全拦截'],
      ['tag-red', '负面争议'],
      ['tag-amber', '含提问'],
      ['tag-gray', '闲聊'],
      ['tag-amber', '需人工'],
      ['tag-gray', '自动过滤'],
      ['tag-gray', '自动过滤'],
    ]

    expectedBadges.forEach(([cls, text], idx) => {
      const badge = trList[idx].querySelector('.video-badge-row .tag')
      assert.ok(badge, `Row ${idx} should render watch badge`)
      assert.equal(badge.textContent.trim(), text)
      assert.ok(badge.classList.contains(cls), `Row ${idx} badge expected class ${cls}`)
    })
  } finally {
    if (app) app.unmount()
    env.restore()
  }
})

test('CommentWatchPage: 5 short-reason dual-tags + P0 历史人工, 清闲聊 (N) modal with auto-focused 取消 & 10s batch-undo, 短语池 ¥0 draft source, and 已处理 7-filter 自动过滤 view', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  let onWatchUpdatedL1733 = null
  try {
    const calls = []
    let watchUpdatedEvents = 0
    onWatchUpdatedL1733 = () => { watchUpdatedEvents += 1 }
    window.addEventListener('echoframe:watch-updated', onWatchUpdatedL1733)

    let manualItems = [
      {
        commentId: '701',
        content: '加我私信发低价链接，顺便问下续航多久？' + '长'.repeat(600),
        state: 'REVIEW',
        category: 'MANUAL',
        primaryReason: 'SAFETY',
        secondaryReason: 'QUESTION',
        draft: null,
        approvedText: null,
        authorNickname: '广告提问者',
        createdAt: '2026-12-18T07:00:00Z',
        playerReplied: false,
      },
      {
        commentId: '702',
        content: '同芯片贵了一倍，是不是虚高？',
        state: 'REVIEW',
        category: 'MANUAL',
        primaryReason: 'NEGATIVE',
        secondaryReason: 'NEGATIVE',
        draft: null,
        approvedText: null,
        authorNickname: '阿哲同学',
        createdAt: '2026-12-18T06:50:00Z',
        playerReplied: false,
      },
      {
        commentId: '703',
        content: '老哥能对比下去年一代的佩戴压头感吗？',
        state: 'REVIEW',
        category: 'MANUAL',
        primaryReason: null,
        secondaryReason: null,
        draft: null,
        approvedText: null,
        authorNickname: '晓峰老观众',
        createdAt: '2026-12-12T06:40:00Z',
        playerReplied: false,
      },
      {
        commentId: '704',
        content: '短评但模型响应超时退回人工',
        state: 'REVIEW',
        category: 'MANUAL',
        primaryReason: 'UNDECIDED',
        secondaryReason: null,
        draft: null,
        approvedText: null,
        authorNickname: '路人丁',
        createdAt: '2026-12-18T06:30:00Z',
        playerReplied: false,
      },
      {
        commentId: '705',
        content: '评'.repeat(610),
        state: 'REVIEW',
        category: 'MANUAL',
        primaryReason: 'UNDECIDED',
        secondaryReason: null,
        draft: null,
        approvedText: null,
        authorNickname: '长评发烧友',
        createdAt: '2026-12-18T06:20:00Z',
        playerReplied: false,
      },
      {
        commentId: '706',
        content: '路过打个卡，前排占座～',
        state: 'REVIEW',
        category: 'MANUAL',
        primaryReason: 'CHAT',
        secondaryReason: null,
        draft: null,
        approvedText: null,
        authorNickname: '摸鱼打卡人',
        createdAt: '2026-12-18T06:10:00Z',
        playerReplied: false,
      },
      {
        commentId: '707',
        content: '先插个眼，下班回家慢慢看。',
        state: 'REVIEW',
        category: 'MANUAL',
        primaryReason: 'CHAT',
        secondaryReason: null,
        draft: null,
        approvedText: null,
        authorNickname: '深夜刷机党',
        createdAt: '2026-12-18T06:05:00Z',
        playerReplied: false,
      },
    ]
    let totalChatCount = 3

    const draftItems = [
      {
        commentId: '801',
        content: '讲得真好！',
        state: 'REVIEW',
        category: 'THANKS',
        primaryReason: 'FAST_PRAISE_POOL',
        secondaryReason: null,
        draft: '感谢观看和认可～',
        approvedText: null,
        authorNickname: '小陈',
        createdAt: '2026-12-18T07:10:00Z',
        playerReplied: false,
      },
      {
        commentId: '802',
        content: '谢谢分享',
        state: 'REVIEW',
        category: 'THANKS',
        primaryReason: null,
        secondaryReason: null,
        draft: '谢谢支持！',
        approvedText: null,
        authorNickname: '小北',
        createdAt: '2026-12-18T07:08:00Z',
        playerReplied: false,
      },
      {
        commentId: '803',
        content: '这套地铁对比录音真的很有参考价值！',
        state: 'REVIEW',
        category: 'SUGGESTED',
        primaryReason: null,
        secondaryReason: null,
        draft: '实测有帮到你就好，欢迎多交流！',
        approvedText: null,
        authorNickname: '周同学',
        createdAt: '2026-12-18T07:06:00Z',
        playerReplied: false,
      },
    ]

    const allHistoryItems = [
      {
        commentId: '851',
        content: '@小李 快来看这个评测',
        state: 'DISMISSED',
        category: 'MANUAL',
        primaryReason: 'AUTO_AT_CHAT',
        secondaryReason: null,
        authorNickname: '热心老王',
        createdAt: '2026-12-18T05:50:00Z',
        playerReplied: false,
      },
      {
        commentId: '852',
        content: '已三连',
        state: 'DISMISSED',
        category: 'THANKS',
        primaryReason: 'FAST_PRAISE_IGNORE',
        secondaryReason: null,
        authorNickname: '纯水赞观众',
        createdAt: '2026-12-18T05:45:00Z',
        playerReplied: false,
      },
      {
        commentId: '853',
        content: '收藏了！',
        state: 'SENT',
        category: 'THANKS',
        primaryReason: 'FAST_PRAISE_POOL',
        secondaryReason: null,
        approvedText: '感谢点赞收藏！',
        authorNickname: '短语池观众',
        createdAt: '2026-12-18T05:40:00Z',
        playerReplied: false,
      },
      {
        commentId: '854',
        content: '太贵了吧，到底值不值？',
        state: 'DISMISSED',
        category: 'MANUAL',
        primaryReason: 'NEGATIVE',
        secondaryReason: 'QUESTION',
        authorNickname: '争议观众',
        createdAt: '2026-12-18T05:35:00Z',
        playerReplied: false,
      },
      {
        commentId: '855',
        content: '早期无细分原因人工归档',
        state: 'DISMISSED',
        category: 'MANUAL',
        primaryReason: null,
        secondaryReason: null,
        authorNickname: '老观众',
        createdAt: '2026-12-10T05:30:00Z',
        playerReplied: false,
      },
    ]

    let clearedChatStash = []

    const api = loadApiModule((cfg) => {
      calls.push(cfg)
      if (cfg.url === '/creator/videos/9002/comment-watch' && cfg.method === 'GET') {
        const reqTab = cfg.params.tab
        const activeTab = reqTab === 'auto' ? 'manual' : reqTab
        let list = []
        if (activeTab === 'manual') {
          list = manualItems
        } else if (activeTab === 'draft') {
          list = draftItems
        } else if (activeTab === 'history') {
          if (cfg.params.historyFilter === 'auto_filtered') {
            list = allHistoryItems.filter(
              (it) =>
                it.state === 'DISMISSED' &&
                (it.primaryReason === 'AUTO_AT_CHAT' || it.primaryReason === 'FAST_PRAISE_IGNORE')
            )
          } else {
            list = allHistoryItems
          }
        }
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            videoTitle: 'PR2 原因双标签与清闲聊验证视频',
            published: true,
            state: 'ACTIVE',
            endsAt: new Date(Date.now() + 24 * 3600000).toISOString(),
            activeTab,
            counts: {
              failed: 0,
              manual: manualItems.length + Math.max(0, totalChatCount - manualItems.filter((x) => x.primaryReason === 'CHAT').length),
              draft: draftItems.length,
              history: allHistoryItems.length,
              pending: 0,
              chat: totalChatCount,
            },
            activeBatches: [],
            hasMore: totalChatCount > 2,
            page: cfg.params.page || 1,
            items: list,
          },
        })
      }
      if (cfg.url === '/creator/videos/9002/comment-watch/batch-dismiss' && cfg.method === 'POST') {
        if (cfg.data.dismissChatAll === true) {
          clearedChatStash = manualItems.filter((x) => x.primaryReason === 'CHAT')
          manualItems = manualItems.filter((x) => x.primaryReason !== 'CHAT')
          totalChatCount = 0
          const dGrace = new Date(Date.now() + 9000).toISOString()
          return Promise.resolve({
            code: 200,
            data: {
              dismissedCount: 3,
              dismissedIds: ['706', '707', '708'],
              batchKey: dGrace,
              graceEndsAt: dGrace,
            },
          })
        }
        return Promise.resolve({ code: 200, data: { dismissedCount: 0, dismissedIds: [] } })
      }
      if (cfg.url === '/creator/videos/9002/comment-watch/batch-undo' && cfg.method === 'POST') {
        if (cfg.data.opType === 'dismiss') {
          manualItems = [...manualItems, ...clearedChatStash]
          clearedChatStash = []
          totalChatCount = 3
          return Promise.resolve({
            code: 200,
            data: { revertedCount: cfg.data.commentIds.length, alreadySentCount: 0 },
          })
        }
      }
      return Promise.resolve({ code: 200, data: true })
    })

    const userState = Vue.reactive({ isLogin: true, user: { userId: '101' } })
    const CommentWatchPage = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      '@/store/user': { useUserStore: () => userState },
      '@/api/commentWatch': api,
    })

    const router = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: CommentWatchPage, props: true },
      ],
    })
    await router.push('/platform/comment-watch/9002')
    await router.isReady()

    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(router)
    const root = document.getElementById('root')
    app.mount(root)
    await flushUi()

    // 1. Verify 5 short-reason dual tags, deduplication, max-2 cap, and P0 NULL 历史人工 badge
    const manualRows = Array.from(root.querySelectorAll('.comment-row'))
    assert.equal(manualRows.length, 7)

    // Row 0: SAFETY + QUESTION + >600 chars -> strictly capped at 2 tags: 安全拦截 (tag-red) & 含提问 (tag-amber)
    const r0Tags = Array.from(manualRows[0].querySelectorAll('.comment-tags .tag'))
    assert.equal(r0Tags.length, 2)
    assert.equal(r0Tags[0].textContent.trim(), '安全拦截')
    assert.ok(r0Tags[0].classList.contains('tag-red'))
    assert.equal(r0Tags[1].textContent.trim(), '含提问')
    assert.ok(r0Tags[1].classList.contains('tag-amber'))

    // Row 1: NEGATIVE + duplicate NEGATIVE -> deduplicated to 1 tag: 负面争议 (tag-red)
    const r1Tags = Array.from(manualRows[1].querySelectorAll('.comment-tags .tag'))
    assert.equal(r1Tags.length, 1)
    assert.equal(r1Tags[0].textContent.trim(), '负面争议')
    assert.ok(r1Tags[0].classList.contains('tag-red'))

    // Row 2: P0 NULL primaryReason -> 历史人工 (tag-gray) with title="历史人工项（未细分原因）"
    const r2Tags = Array.from(manualRows[2].querySelectorAll('.comment-tags .tag'))
    assert.equal(r2Tags.length, 1)
    assert.equal(r2Tags[0].textContent.trim(), '历史人工')
    assert.ok(r2Tags[0].classList.contains('tag-gray'))
    assert.equal(r2Tags[0].getAttribute('title'), '历史人工项（未细分原因）')

    // Row 3: UNDECIDED (<=600 chars) -> 系统未判定 (tag-gray)
    const r3Tags = Array.from(manualRows[3].querySelectorAll('.comment-tags .tag'))
    assert.equal(r3Tags.length, 1)
    assert.equal(r3Tags[0].textContent.trim(), '系统未判定')
    assert.ok(r3Tags[0].classList.contains('tag-gray'))

    // Row 4: UNDECIDED (>600 chars) -> merged into single 超长评 (>600字) (tag-gray)
    const r4Tags = Array.from(manualRows[4].querySelectorAll('.comment-tags .tag'))
    assert.equal(r4Tags.length, 1)
    assert.equal(r4Tags[0].textContent.trim(), '超长评 (>600字)')
    assert.ok(r4Tags[0].classList.contains('tag-gray'))

    // Row 5: CHAT -> 闲聊 (tag-gray)
    const r5Tags = Array.from(manualRows[5].querySelectorAll('.comment-tags .tag'))
    assert.equal(r5Tags.length, 1)
    assert.equal(r5Tags[0].textContent.trim(), '闲聊')
    assert.ok(r5Tags[0].classList.contains('tag-gray'))

    // 2. Pre-select row 0, then test 清闲聊 (3) button & confirmation modal
    const row0Checkbox = manualRows[0].querySelector('input[type="checkbox"]')
    row0Checkbox.checked = true
    row0Checkbox.dispatchEvent(new Event('change'))
    await flushUi()
    assert.match(root.querySelector('.wb-command-bar').textContent, /忽略 \(1\)/)

    const clearChatBtn = Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) =>
      b.textContent.includes('清闲聊')
    )
    assert.ok(clearChatBtn)
    assert.equal(clearChatBtn.textContent.trim(), '清闲聊 (3)')
    assert.ok(clearChatBtn.classList.contains('btn-amber-outline'))
    assert.equal(clearChatBtn.disabled, false)

    // Open modal -> verify ARIA attributes, title, subtitle, notice, preview list, cross-page note, and safe focus on 取消
    clearChatBtn.click()
    await flushUi()

    let chatModal = root.querySelector('.clear-chat-modal')
    assert.ok(chatModal)
    assert.equal(chatModal.getAttribute('role'), 'dialog')
    assert.equal(chatModal.getAttribute('aria-modal'), 'true')
    assert.equal(chatModal.getAttribute('aria-labelledby'), 'clear-chat-modal-title')
    assert.equal(
      chatModal.querySelector('#clear-chat-modal-title').textContent.trim(),
      '一键忽略这 3 条纯闲聊？'
    )
    assert.match(chatModal.textContent, /仅移入「已处理」归档，不会向观众公开发出回复/)
    assert.match(
      chatModal.textContent,
      /以下评论均被系统判定为无提问、无批评的纯闲聊，忽略后 10 秒内可通过右下角按钮一键撤销还原。/
    )

    const previewItems = Array.from(chatModal.querySelectorAll('.dialog-preview-item'))
    assert.equal(previewItems.length, 2)
    assert.match(previewItems[0].textContent, /闲聊/)
    assert.match(previewItems[0].textContent, /摸鱼打卡人：路过打个卡，前排占座～/)
    assert.match(previewItems[1].textContent, /深夜刷机党：先插个眼，下班回家慢慢看。/)
    assert.match(chatModal.querySelector('.dialog-preview-more').textContent, /另有 1 条纯闲聊位于其他分页/)

    // Default safe focus lands on 取消
    assert.ok(document.activeElement)
    assert.equal(document.activeElement.textContent.trim(), '取消')

    // Escape closes modal
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushUi()
    assert.equal(root.querySelector('.clear-chat-modal'), null)

    // Re-open & click backdrop closes modal
    clearChatBtn.click()
    await flushUi()
    chatModal = root.querySelector('.clear-chat-modal')
    chatModal.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    await flushUi()
    assert.equal(root.querySelector('.clear-chat-modal'), null)

    // Re-open & confirm clear-chat
    clearChatBtn.click()
    await flushUi()
    chatModal = root.querySelector('.clear-chat-modal')
    const confirmClearBtn = Array.from(chatModal.querySelectorAll('button')).find((b) =>
      b.textContent.includes('确认忽略这 3 条')
    )
    assert.ok(confirmClearBtn)
    const eventsBeforeClear = watchUpdatedEvents
    confirmClearBtn.click()
    await flushUi()

    // Modal closed, API received { dismissChatAll: true }, selectedManualIds cleared, count now 0 (disabled)
    assert.equal(root.querySelector('.clear-chat-modal'), null)
    const clearCall = calls.find(
      (c) => c.url === '/creator/videos/9002/comment-watch/batch-dismiss' && c.method === 'POST'
    )
    assert.ok(clearCall)
    assert.deepEqual(clearCall.data, { dismissChatAll: true })
    assert.match(root.querySelector('.wb-command-bar').textContent, /忽略 \(0\)/)
    const afterClearBtn = Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) =>
      b.textContent.includes('清闲聊')
    )
    assert.equal(afterClearBtn.textContent.trim(), '清闲聊 (0)')
    assert.equal(afterClearBtn.disabled, true)
    assert.ok(watchUpdatedEvents > eventsBeforeClear)

    // 10s undo toast restores all 3 chat items via batch-undo (opType='dismiss')
    const undoToast = Array.from(root.querySelectorAll('.wb-toast-stack .toast-undo')).find((t) =>
      t.textContent.includes('已忽略 3 条记录')
    )
    assert.ok(undoToast)
    Array.from(undoToast.querySelectorAll('button'))
      .find((b) => b.textContent.trim() === '撤销')
      .click()
    await flushUi()

    const undoCall = calls.find(
      (c) => c.url === '/creator/videos/9002/comment-watch/batch-undo' && c.method === 'POST'
    )
    assert.ok(undoCall)
    assert.deepEqual(undoCall.data.commentIds, ['706', '707', '708'])
    assert.equal(undoCall.data.opType, 'dismiss')
    assert.equal(typeof undoCall.data.batchKey, 'string')
    assert.ok(undoCall.data.batchKey.length > 0)
    const restoredClearBtn = Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) =>
      b.textContent.includes('清闲聊')
    )
    assert.equal(restoredClearBtn.textContent.trim(), '清闲聊 (3)')
    assert.equal(restoredClearBtn.disabled, false)

    // 3. Switch to AI 待确认 queue -> verify 短语池 ¥0 vs 内置规则 vs AI 拟稿
    root.querySelectorAll('.queue-btn')[2].click()
    await flushUi()
    const dRows = Array.from(root.querySelectorAll('.comment-row'))
    assert.equal(dRows.length, 3)
    const d0Tag = dRows[0].querySelector('.comment-tags .tag')
    assert.equal(d0Tag.textContent.trim(), '短语池 ¥0')
    assert.ok(d0Tag.classList.contains('tag-green'))
    const d1Tag = dRows[1].querySelector('.comment-tags .tag')
    assert.equal(d1Tag.textContent.trim(), '内置规则')
    assert.ok(d1Tag.classList.contains('tag-green'))
    const d2Tag = dRows[2].querySelector('.comment-tags .tag')
    assert.equal(d2Tag.textContent.trim(), 'AI 拟稿')
    assert.ok(d2Tag.classList.contains('tag-gray'))

    // 4. Switch to 已处理 queue -> verify 7-option filter bar + 自动过滤 filter & labels
    root.querySelectorAll('.queue-btn')[3].click()
    await flushUi()
    const histFilterBtns = Array.from(root.querySelectorAll('.history-subfilter-bar .seg-btn'))
    assert.deepEqual(
      histFilterBtns.map((b) => b.textContent.trim()),
      ['全部', '待发送', '已发送', '已撤回', '已忽略', '自动过滤', '已失效']
    )

    // Click 自动过滤
    histFilterBtns[5].click()
    await flushUi()
    assert.equal(calls.at(-1).params.historyFilter, 'auto_filtered')
    const autoFilteredRows = Array.from(root.querySelectorAll('.comment-row'))
    assert.equal(autoFilteredRows.length, 2)

    // AUTO_AT_CHAT row: source '纯@直通 · ¥0' + state '自动过滤 · 纯@好友' (no extra reason tags)
    const af0Tags = Array.from(autoFilteredRows[0].querySelectorAll('.comment-tags .tag'))
    assert.deepEqual(
      af0Tags.map((t) => t.textContent.trim()),
      ['纯@直通 · ¥0', '自动过滤 · 纯@好友']
    )

    // FAST_PRAISE_IGNORE row: source '纯水赞直通 · ¥0' + state '自动过滤 · 纯水赞'
    const af1Tags = Array.from(autoFilteredRows[1].querySelectorAll('.comment-tags .tag'))
    assert.deepEqual(
      af1Tags.map((t) => t.textContent.trim()),
      ['纯水赞直通 · ¥0', '自动过滤 · 纯水赞']
    )

    // Click 全部 -> verify FAST_PRAISE_POOL source ('短语池 ¥0'), MANUAL dual reason tags, and legacy 历史人工 in history
    histFilterBtns[0].click()
    await flushUi()
    const allHistRows = Array.from(root.querySelectorAll('.comment-row'))
    assert.equal(allHistRows.length, 5)
    assert.deepEqual(
      Array.from(allHistRows[2].querySelectorAll('.comment-tags .tag')).map((t) => t.textContent.trim()),
      ['短语池 ¥0', '已发送']
    )
    assert.deepEqual(
      Array.from(allHistRows[3].querySelectorAll('.comment-tags .tag')).map((t) => t.textContent.trim()),
      ['负面争议', '含提问', '人工处理', '已忽略']
    )
    const legacyHistTag = allHistRows[4].querySelector('.comment-tags .tag')
    assert.equal(legacyHistTag.textContent.trim(), '历史人工')
    assert.equal(legacyHistTag.getAttribute('title'), '历史人工项（未细分原因）')
  } finally {
    if (onWatchUpdatedL1733) window.removeEventListener('echoframe:watch-updated', onWatchUpdatedL1733)
    if (app) app.unmount()
    env.restore()
  }
})

test('CommentWatchPage highlights selected manual review rows', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  try {
    const pageApi = loadApiModule((cfg) => {
      if (cfg.url === '/creator/videos/9005/comment-watch' && cfg.method === 'GET') {
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            videoTitle: '测试视频长标题用于悬停提示展示',
            published: true,
            state: 'ACTIVE',
            endsAt: '2026-12-20T00:00:00Z',
            activeTab: 'manual',
            counts: { failed: 0, manual: 1, draft: 0, history: 0, pending: 0, chat: 0 },
            items: [
              {
                commentId: '701',
                content: '请问镜头口径多少？',
                state: 'REVIEW',
                category: 'MANUAL',
                primaryReason: 'QUESTION',
                authorNickname: '观众A',
                createdAt: '2026-12-18T10:00:00Z',
                playerReplied: false,
              },
            ],
            activeBatches: [],
            hasMore: false,
            page: 1,
          },
        })
      }
      return Promise.resolve({ code: 200, data: {} })
    })

    const wbUser = Vue.reactive({ isLogin: true, user: { userId: '1' } })
    const CommentWatchPage = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue,
      'vue-router': { useRouter: () => ({ push() {}, replace: () => Promise.resolve() }) },
      '@/store/user': { useUserStore: () => wbUser },
      '@/api/commentWatch': pageApi,
    })

    app = Vue.createApp(CommentWatchPage, { videoId: '9005' })
    app.mount(root)
    await flushUi()

    // Manual row checkbox adds .selected-row highlight
    const manualCb = root.querySelector('.comment-row .cb-modern')
    manualCb.checked = true
    manualCb.dispatchEvent(new Event('change'))
    await flushUi()
    assert.ok(root.querySelector('.comment-row').classList.contains('selected-row'))

  } finally {
    if (app) app.unmount()
    env.restore()
  }
})

test('CommentWatchPage reports ALREADY_SENT, PLAYER_REPLIED, DELETED receipts and focuses cancel on stop modal', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  try {
    const api = loadApiModule((cfg) => {
      if (cfg.url === '/creator/videos/801/comment-watch' && cfg.method === 'GET') {
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            videoTitle: '测试批量跳过回执视频',
            published: true,
            state: 'ACTIVE',
            endsAt: '2026-12-20T00:00:00Z',
            activeTab: 'draft',
            counts: { failed: 0, manual: 0, draft: 4, history: 0, pending: 0, chat: 0 },
            items: [
              { commentId: '101', content: '干货1', state: 'REVIEW', category: 'SUGGESTED', draft: '谢谢1', authorNickname: '粉1', createdAt: '2026-12-18T10:00:00Z', playerReplied: false },
              { commentId: '102', content: '干货2', state: 'REVIEW', category: 'SUGGESTED', draft: '谢谢2', authorNickname: '粉2', createdAt: '2026-12-18T10:01:00Z', playerReplied: false },
              { commentId: '103', content: '干货3', state: 'REVIEW', category: 'SUGGESTED', draft: '谢谢3', authorNickname: '粉3', createdAt: '2026-12-18T10:02:00Z', playerReplied: false },
              { commentId: '104', content: '干货4', state: 'REVIEW', category: 'SUGGESTED', draft: '谢谢4', authorNickname: '粉4', createdAt: '2026-12-18T10:03:00Z', playerReplied: false },
            ],
            activeBatches: [],
            hasMore: false,
            page: 1,
          },
        })
      }
      if (cfg.url === '/creator/videos/801/comment-watch/batch-approve' && cfg.method === 'POST') {
        return Promise.resolve({
          code: 200,
          data: {
            queuedCount: 1,
            queuedIds: ['101'],
            graceEndsAt: '2026-12-18T10:05:10Z',
            skippedItems: [
              { commentId: '102', reason: 'ALREADY_SENT' },
              { commentId: '103', reason: 'PLAYER_REPLIED' },
              { commentId: '104', reason: 'DELETED' },
            ],
          },
        })
      }
      return Promise.resolve({ code: 200, data: {} })
    })

    const wbUser = Vue.reactive({ isLogin: true, user: { userId: '1' } })
    const CommentWatchPage = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue,
      'vue-router': { useRouter: () => ({ push() {}, replace: () => Promise.resolve() }) },
      '@/store/user': { useUserStore: () => wbUser },
      '@/api/commentWatch': api,
    })

    app = Vue.createApp(CommentWatchPage, { videoId: '801' })
    const root = document.getElementById('root')
    app.mount(root)
    await flushUi()

    // Select all 4 and send batchApprove
    const selectAllCb = root.querySelector('.wb-command-bar input[type="checkbox"]')
    selectAllCb.checked = true
    selectAllCb.dispatchEvent(new Event('change'))
    await flushUi()
    Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) => b.textContent.includes('批量发送')).click()
    await flushUi()
    Array.from(root.querySelectorAll('.confirm-popover button')).find((b) => b.textContent.includes('确认发送')).click()
    await flushUi()

    // Receipt toast reports queued + ALREADY_SENT + PLAYER_REPLIED + DELETED cleanly
    const toastStack = root.querySelector('.wb-toast-stack')
    assert.ok(toastStack)
    assert.match(toastStack.textContent, /已删 1/)
    assert.match(toastStack.textContent, /播放页已回 1/)
    assert.match(toastStack.textContent, /已发出 1/)

    // Click 停止值守 -> cancel button receives focus
    Array.from(root.querySelectorAll('.wb-top-actions button')).find((b) => b.textContent.includes('停止值守')).click()
    await flushUi()
    const modalButtons = Array.from(root.querySelectorAll('.dialog-footer button'))
    const cancelStopBtn = modalButtons.find((b) => b.textContent.trim().includes('继续值守'))
    assert.ok(cancelStopBtn)
    assert.equal(document.activeElement, cancelStopBtn, 'Stop-watch modal must autofocus Continue/Cancel button')
  } finally {
    if (app) app.unmount()
    env.restore()
  }
})

test('commentWatch helpers cover error extraction, IME check, Safari date parsing, before pagination and pub/sub', async () => {
  const calls = []
  const api = loadApiModule((cfg) => {
    calls.push(cfg)
    return Promise.resolve({ code: 200, data: {} })
  })

  // extractRequestError avoids [object Object] / status code leakage and falls back cleanly
  assert.equal(api.extractRequestError({ response: { data: { message: '草稿包含违禁词' } } }, '默认'), '草稿包含违禁词')
  assert.equal(api.extractRequestError(new Error('Request failed with status code 502'), '网络异常'), '网络异常')
  assert.equal(api.extractRequestError({ message: '[object Object]' }, '操作失败'), '操作失败')
  assert.equal(api.extractRequestError(null, '兜底文案'), '兜底文案')

  // isImeComposing detects both standard isComposing and legacy keyCode 229
  assert.equal(api.isImeComposing({ isComposing: true }), true)
  assert.equal(api.isImeComposing({ isComposing: false, keyCode: 229 }), true)
  assert.equal(api.isImeComposing({ isComposing: false, keyCode: 13 }), false)

  // Safari SQL date string ('YYYY-MM-DD HH:mm:ss') parses validly and formats 24h without NaN
  const parsedMs = api.parseWatchDateMs('2026-12-18 14:30:05')
  assert.ok(Number.isFinite(parsedMs))
  const formattedTime = api.formatWatchTime('2026-12-18 14:30:05')
  assert.match(formattedTime, /14:30/)
  assert.equal(api.formatWatchTime('not-a-date'), 'not-a-date')
  assert.equal(api.formatWatchTime(''), '')
  assert.equal(api.formatRemainingHours(new Date(1000 + 2 * 3600000).toISOString(), 1000), '2h')
  assert.equal(api.formatRemainingHours(new Date(1000 + 120000).toISOString(), 1000), '1h')

  // Cursor before skips default tab/page when provided
  await api.fetchVideoCommentWatch('9001', { before: 'cursor-99', hidePlayerReplied: true })
  assert.equal(calls.length, 1)
  assert.equal(calls[0].params.before, 'cursor-99')
  assert.equal(calls[0].params.hidePlayerReplied, true)
  assert.equal('tab' in calls[0].params, false)
  assert.equal('page' in calls[0].params, false)

  // subscribeCommentWatchUpdates delivers and unsubscribes
  let hits = 0
  const unsub = api.subscribeCommentWatchUpdates(() => { hits += 1 })
  api.notifyCommentWatchUpdated()
  assert.equal(hits, 1)
  unsub()
  api.notifyCommentWatchUpdated()
  assert.equal(hits, 1)
})

test('CommentWatchPage preserves quiet-load locks, drag-safe backdrop, modal-local errors and ?tab=history deep link', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  try {
    let failQuiet = false
    let deferNextGet = null
    let failDismissSingle = false
    let failClearChat = false
    let failStopWatch = false
    let manualRowContent = '前排打卡'
    const batchGraceIso = new Date(Date.now() + 9000).toISOString()

    const api = loadApiModule((cfg) => {
      if (cfg.url === '/creator/videos/9005/comment-watch' && cfg.method === 'GET') {
        if (deferNextGet) {
          const holder = deferNextGet
          deferNextGet = null
          holder.signal = cfg.signal
          return new Promise((resolve, reject) => {
            holder.resolve = resolve
            holder.reject = reject
            cfg.signal?.addEventListener('abort', () => {
              reject(Object.assign(new Error('Aborted'), { name: 'AbortError' }))
            })
          })
        }
        if (failQuiet) return Promise.reject('后台刷新失败')
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            videoTitle: '测试长标题回归视频',
            published: true,
            state: 'ACTIVE',
            endsAt: new Date(Date.now() + 24 * 3600000).toISOString(),
            activeBatches: [
              { batchKey: batchGraceIso, graceEndsAt: batchGraceIso, commentIds: ['9005111'], count: 1 },
            ],
            counts: { failed: 0, manual: 1, draft: 0, history: 1, pending: 0, chat: 2 },
            items: cfg.params?.tab === 'history'
              ? [{ commentId: '9005101', content: '历史评论', state: 'SENT', category: 'SUGGESTED', approvedText: '谢谢', authorNickname: '观众甲', createdAt: '2026-12-18T10:00:00Z' }]
              : [
                { commentId: '9005102', content: manualRowContent, state: 'REVIEW', category: 'MANUAL', primaryReason: 'CHAT', authorNickname: '观众乙', createdAt: '2026-12-18T10:05:00Z' },
              ],
          },
        })
      }
      if (cfg.url === '/creator/videos/9005/comment-watch/batch-dismiss' && cfg.method === 'POST' && failDismissSingle && !cfg.data?.dismissChatAll) {
        failDismissSingle = false
        return Promise.reject('该评论已被处理')
      }
      if (cfg.url === '/creator/videos/9005/comment-watch/batch-dismiss' && cfg.method === 'POST' && failClearChat) {
        return Promise.reject('清闲聊失败，请稍后重试')
      }
      if (cfg.url === '/creator/videos/9005/comment-watch/stop' && cfg.method === 'POST' && failStopWatch) {
        return Promise.reject('停止值守服务繁忙')
      }
      return Promise.resolve({ code: 200, data: {} })
    })

    const userState = Vue.reactive({ isLogin: true, user: { userId: '101' } })
    const CommentWatchPage = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      '@/store/user': { useUserStore: () => userState },
      '@/api/commentWatch': api,
    })

    const router = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/platform/comment', name: 'CommentManage', component: { render: () => Vue.h('div', 'portal') } },
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: CommentWatchPage, props: true },
      ],
    })
    await router.push('/platform/comment-watch/9005?tab=history')
    await router.isReady()

    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(router)
    const root = document.getElementById('root')
    app.mount(root)
    await flushUi()

    // Deep link ?tab=history activates 已处理 initially
    const activeTab = root.querySelector('.queue-btn[aria-pressed="true"]')
    assert.ok(activeTab && activeTab.textContent.includes('已处理'))

    // Switch to 需人工 & verify concurrent non-quiet load -> interrupted by failing quiet load unlocks loading=false
    root.querySelectorAll('.queue-btn')[1].click()
    await flushUi()
    assert.equal(root.querySelector('.wb-feed-stage')?.getAttribute('aria-busy'), 'false')
    assert.equal(root.querySelector('.comment-row')?.textContent.includes('前排打卡'), true)

    // Hold a non-quiet reload in flight via 隐藏已回 toggle (loading=true, aria-busy="true")
    const inFlightHolder = {}
    deferNextGet = inFlightHolder
    const hideRepliedBtn = Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) =>
      b.textContent.includes('隐藏已回')
    )
    assert.ok(hideRepliedBtn)
    hideRepliedBtn.click()
    await Vue.nextTick()
    assert.equal(root.querySelector('.wb-feed-stage')?.getAttribute('aria-busy'), 'true')
    assert.equal(inFlightHolder.signal?.aborted, false)

    // Broadcast while non-quiet load is active must NOT abort the in-flight load
    api.notifyCommentWatchUpdated()
    await Vue.nextTick()
    assert.equal(inFlightHolder.signal?.aborted, false)

    // Dismiss failure triggers a quiet load(current, true) that aborts the non-quiet load and then fails itself;
    // loading must STILL unlock back to false so subsequent polls & actions work cleanly.
    failDismissSingle = true
    failQuiet = true
    const rowIgnoreBtn = Array.from(root.querySelectorAll('.comment-row .reply-inline-bar button')).find((b) =>
      b.textContent.trim() === '忽略'
    )
    assert.ok(rowIgnoreBtn)
    rowIgnoreBtn.click()
    await flushUi()
    assert.equal(inFlightHolder.signal?.aborted, true, 'quiet recovery load must supersede in-flight non-quiet load')
    assert.equal(root.querySelector('.wb-feed-stage')?.getAttribute('aria-busy'), 'false', 'failing quiet load must still unlock loading=false')
    assert.match(root.querySelector('.wb-error-banner[role="alert"]')?.textContent || '', /该评论已被处理/)

    // Because loading is unlocked, a subsequent quiet poll recovers and renders updated server content
    failQuiet = false
    manualRowContent = '前排打卡已同步刷新'
    api.notifyCommentWatchUpdated()
    await flushUi()
    assert.equal(root.querySelector('.comment-row')?.textContent.includes('前排打卡已同步刷新'), true)

    // Drag-out backdrop guard: pointerdown inside card + overlay click must NOT close modal
    const clearBtn = Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) => b.textContent.includes('清闲聊'))
    clearBtn.click()
    await flushUi()
    let chatOverlay = root.querySelector('.clear-chat-modal')
    let chatCard = chatOverlay.querySelector('.dialog-card')
    chatCard.dispatchEvent(new MouseEvent('pointerdown', { bubbles: true }))
    chatOverlay.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    await flushUi()
    assert.ok(root.querySelector('.clear-chat-modal'), 'dragging from card to backdrop must not close modal')

    // Confirm failure keeps modal open and shows inline error
    failClearChat = true
    Array.from(chatOverlay.querySelectorAll('button')).find((b) => b.textContent.includes('确认忽略')).click()
    await flushUi()
    assert.ok(root.querySelector('.clear-chat-modal'))
    assert.match(root.querySelector('.clear-chat-modal .modal-inline-alert').textContent, /清闲聊失败，请稍后重试/)

    // Direct overlay click (no inside pointerdown) closes modal cleanly
    root.querySelector('.clear-chat-modal').dispatchEvent(new MouseEvent('click', { bubbles: true }))
    await flushUi()
    assert.equal(root.querySelector('.clear-chat-modal'), null)

    // Stop-watch failure keeps stop modal open and renders inline error
    failStopWatch = true
    Array.from(root.querySelectorAll('button')).find((b) => b.textContent.includes('停止值守')).click()
    await flushUi()
    const stopOverlay = root.querySelector('[aria-labelledby="stop-watch-modal-title"]')
    assert.ok(stopOverlay)
    Array.from(stopOverlay.querySelectorAll('button')).find((b) => b.textContent.includes('确认停止值守')).click()
    await flushUi()
    assert.ok(root.querySelector('[aria-labelledby="stop-watch-modal-title"]'))
    assert.match(root.querySelector('[aria-labelledby="stop-watch-modal-title"] .modal-inline-alert').textContent, /停止值守服务繁忙/)

    // Close stop modal cleanly
    root.querySelector('[aria-labelledby="stop-watch-modal-title"]').dispatchEvent(new MouseEvent('click', { bubbles: true }))
    await flushUi()
    assert.equal(root.querySelector('[aria-labelledby="stop-watch-modal-title"]'), null)
  } finally {
    if (app) app.unmount()
    env.restore()
  }
})

test('CommentManagePortal guards IME composition and clears state on logout', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  try {
    // Part C: CommentManagePortal IME Enter guard on search + logout reset
    let feedbackCalls = 0
    const portalApi = loadApiModule((cfg) => {
      if (cfg.url === '/creator/feedback') {
        feedbackCalls += 1
        return Promise.resolve({
          code: 200,
          data: { items: [{ itemId: '1800000000000000101', videoId: '1800000000000000201', title: '作品一', content: '厉害了', nickname: '观众', createdAt: '2026-12-18T10:00:00Z' }], hasMore: false },
        })
      }
      if (cfg.url === '/creator/comment-watch/videos') {
        return Promise.resolve({ code: 200, data: { available: true, admin: false, summary: { activeVideoCount: 0, totalPendingCount: 0 }, items: [] } })
      }
      if (cfg.url === '/creator/videos') {
        return Promise.resolve({ code: 200, data: { items: [], hasMore: false } })
      }
      return Promise.resolve({ code: 200, data: {} })
    })
    const portalUser = Vue.reactive({ isLogin: true, user: { userId: '101' } })
    const CommentManagePortal = loadVueSfc('../src/views/platform/children/CommentManagePortal.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      'element-plus': { ElMessage: { success() {}, error() {} } },
      '@/store/user': { useUserStore: () => portalUser },
      '@/lib/media': { mediaUrl: (v) => v },
      '@/api/commentWatch': portalApi,
    })
    const pRouter = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/platform/comment', name: 'CommentManage', component: CommentManagePortal },
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: { render: () => Vue.h('div') } },
        { path: '/platform/manuscripts', component: { render: () => Vue.h('div') } },
      ],
    })
    await pRouter.push('/platform/comment')
    await pRouter.isReady()
    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(pRouter)
    app.mount(root)
    await flushUi()

    const beforeSearch = feedbackCalls
    const searchInput = root.querySelector('.search-input')
    searchInput.value = '拼'
    searchInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', isComposing: true, bubbles: true }))
    await flushUi()
    assert.equal(feedbackCalls, beforeSearch, 'IME composing Enter must not trigger search')

    assert.ok(root.querySelectorAll('tbody tr').length >= 1, 'logged-in portal must render comment rows')
    portalUser.isLogin = false
    portalUser.user = {}
    await flushUi()
    assert.equal(root.querySelectorAll('tbody tr').length, 0, 'logout must clear comment rows')
    assert.match(root.textContent, /登录状态已失效/)
    app.unmount()
    app = null
  } finally {
    if (app) app.unmount()
    env.restore()
  }
})

test('BroadcastChannel dedup, portal route/auth/badge and archive-replied behavior', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  const savedBC = globalThis.BroadcastChannel
  const origStorageDesc = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  try {
    // 1. commentWatch.js: BroadcastChannel no same-tab self-echo, no localStorage double-fire, fallback on BC throw
    const bcInstances = []
    let bcShouldThrow = false
    class FakeBroadcastChannel {
      constructor(name) {
        if (bcShouldThrow) throw new Error('bc unavailable')
        this.name = name
        this.onmessage = null
        bcInstances.push(this)
      }
      postMessage(msg) {
        for (const ch of bcInstances) {
          if (ch !== this && ch.name === this.name && typeof ch.onmessage === 'function') {
            ch.onmessage({ data: msg })
          }
        }
      }
      close() {
        const idx = bcInstances.indexOf(this)
        if (idx >= 0) bcInstances.splice(idx, 1)
      }
    }
    let storageWrites = 0
    globalThis.BroadcastChannel = FakeBroadcastChannel
    Object.defineProperty(globalThis, 'localStorage', {
      configurable: true,
      value: {
        setItem() { storageWrites += 1 },
        getItem() { return null },
        removeItem() {},
      },
    })
    const syncApi = loadApiModule(() => Promise.resolve({ code: 200, data: {} }))
    let syncHits = 0
    const unsubSync = syncApi.subscribeCommentWatchUpdates(() => { syncHits += 1 })
    syncApi.notifyCommentWatchUpdated()
    assert.equal(syncHits, 1, 'BroadcastChannel must not echo back to same tab senderId')
    assert.equal(storageWrites, 0, 'working BroadcastChannel must not double-write localStorage')
    bcShouldThrow = true
    syncApi.notifyCommentWatchUpdated()
    assert.equal(storageWrites, 1, 'BroadcastChannel failure must fall back to localStorage')
    unsubSync()

    // 2. CommentManagePortal.vue: ?tab=watch <-> /platform/comment watcher, !isLogin prompt, authorReplyText priority, available=false hides watch CTAs
    let portalAvailable = true
    const portalApi = loadApiModule((cfg) => {
      if (cfg.url === '/creator/feedback') {
        return Promise.resolve({
          code: 200,
          data: {
            items: [
              {
                itemId: '1800000000000000301',
                videoId: '1800000000000000410',
                title: '作品十',
                content: '观众问问题',
                nickname: '小明',
                createdAt: '2026-12-18T09:00:00Z',
                authorReplyText: '我在播放页回了',
                watchState: 'ACTIVE',
                watchItemState: 'FAILED',
                watchCategory: 'SUGGESTED',
              },
              {
                itemId: '1800000000000000302',
                videoId: '1800000000000000411',
                title: '作品十一',
                content: '观众评论二',
                nickname: '小红',
                createdAt: '2026-12-18T09:05:00Z',
                watchState: 'NONE',
              },
            ],
            hasMore: false,
          },
        })
      }
      if (cfg.url === '/creator/comment-watch/videos') {
        return Promise.resolve({
          code: 200,
          data: {
            available: portalAvailable,
            admin: false,
            summary: { activeVideoCount: 0, totalPendingCount: 0, totalFailedCount: 0, totalManualCount: 0, totalDraftCount: 0 },
            items: [],
          },
        })
      }
      if (cfg.url === '/creator/videos') {
        return Promise.resolve({ code: 200, data: { items: [], hasMore: false } })
      }
      return Promise.resolve({ code: 200, data: {} })
    })
    const pUser = Vue.reactive({ isLogin: false, user: {} })
    const CommentManagePortal = loadVueSfc('../src/views/platform/children/CommentManagePortal.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      'element-plus': { ElMessage: { success() {}, error() {} } },
      '@/store/user': { useUserStore: () => pUser },
      '@/lib/media': { mediaUrl: (v) => v },
      '@/api/commentWatch': portalApi,
    })
    const navLogs = []
    const pRouter = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/', component: { render: () => Vue.h('div', 'home') } },
        { path: '/platform/comment', name: 'CommentManage', component: CommentManagePortal },
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: { render: () => Vue.h('div', 'wb') } },
        { path: '/platform/manuscripts', component: { render: () => Vue.h('div', 'ms') } },
      ],
    })
    const origPPush = pRouter.push.bind(pRouter)
    pRouter.push = (to) => { navLogs.push(to); return origPPush(to) }
    await pRouter.push('/platform/comment')
    await pRouter.isReady()
    const root = document.getElementById('root')
    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(pRouter)
    app.mount(root)
    await flushUi()
    assert.match(root.textContent, /登录状态已失效/)

    pUser.isLogin = true
    pUser.user = { userId: '101' }
    await flushUi()
    const firstRow = root.querySelectorAll('tbody tr')[0]
    assert.ok(firstRow.querySelector('.tag-green')?.textContent.includes('已回复'))
    Array.from(firstRow.querySelectorAll('button')).find((b) => b.textContent.includes('查看记录')).click()
    await flushUi()
    assert.deepEqual(navLogs[navLogs.length - 1], { name: 'CommentWatch', params: { videoId: '1800000000000000410' }, query: { tab: 'failed' } })

    // Navigate back & toggle ?tab=watch <-> /platform/comment while mounted
    await origPPush('/platform/comment?tab=watch')
    await flushUi()
    assert.equal(root.querySelector('#portal-tab-watch')?.getAttribute('aria-selected'), 'true')
    await origPPush('/platform/comment')
    await flushUi()
    assert.equal(root.querySelector('#portal-tab-all')?.getAttribute('aria-selected'), 'true')

    // available: false hides 开启值守 / 去值守 / 查看记录 CTAs
    portalAvailable = false
    await origPPush('/platform/comment?tab=watch')
    await flushUi()
    await origPPush('/platform/comment')
    await flushUi()
    const rowBtnTexts = Array.from(root.querySelectorAll('tbody button')).map((b) => b.textContent.trim())
    assert.equal(rowBtnTexts.some((t) => t.includes('开启值守')), false)
    assert.equal(rowBtnTexts.some((t) => t.includes('查看记录')), false)
    assert.equal(rowBtnTexts.some((t) => t.includes('去值守')), false)
    app.unmount()
    app = null

    // 4. CommentWatchPage.vue: .archive-replied-btn archives playerReplied row via /archive (not /dismiss), goAccountSettings adds from=watch, invalid param redirects
    const wbCalls = []
    const wbNav = []
    const wbApi = loadApiModule((cfg) => {
      wbCalls.push({ url: cfg.url, method: cfg.method, data: cfg.data })
      if (cfg.url === '/creator/videos/9010/comment-watch' && cfg.method === 'GET') {
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            videoTitle: '归档回归视频',
            published: true,
            state: 'ACTIVE',
            endsAt: new Date(Date.now() + 3600000).toISOString(),
            activeBatches: [],
            counts: { failed: 0, manual: 1, draft: 0, history: 0, pending: 0, chat: 0, playerReplied: 1 },
            items: [
              {
                commentId: '1800000000000000901',
                content: '这期不错',
                state: 'REVIEW',
                category: 'MANUAL',
                primaryReason: 'QUESTION',
                authorNickname: '阿明',
                createdAt: '2026-12-18T11:00:00Z',
                playerReplied: true,
                playerReplyText: '谢谢已回',
                playerReplyAt: '2026-12-18T11:05:00Z',
              },
            ],
          },
        })
      }
      if (cfg.url === '/creator/videos/9010/comment-watch/items/1800000000000000901/archive' && cfg.method === 'POST') {
        return Promise.resolve({ code: 200, data: true })
      }
      return Promise.resolve({ code: 200, data: {} })
    })
    const wbUser = Vue.reactive({ isLogin: true, user: { userId: '101' } })
    const CommentWatchPage = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      '@/store/user': { useUserStore: () => wbUser },
      '@/api/commentWatch': wbApi,
    })
    const wbRouter = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/platform/comment', name: 'CommentManage', component: { render: () => Vue.h('div', 'portal') } },
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: CommentWatchPage, props: true },
      ],
    })
    const origWbPush = wbRouter.push.bind(wbRouter)
    const origWbReplace = wbRouter.replace.bind(wbRouter)
    wbRouter.push = (to) => { wbNav.push({ op: 'push', to }); return origWbPush(to) }
    wbRouter.replace = (to) => { wbNav.push({ op: 'replace', to }); return origWbReplace(to) }
    await wbRouter.push('/platform/comment-watch/9010')
    await wbRouter.isReady()
    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(wbRouter)
    app.mount(root)
    await flushUi()

    for (const btn of root.querySelectorAll('.reply-inline-bar button')) {
      assert.equal(btn.disabled, true, 'reply-inline-bar buttons must stay disabled on playerReplied row')
    }
    const archiveBtn = root.querySelector('.player-reply-box .archive-replied-btn')
    assert.ok(archiveBtn && archiveBtn.textContent.includes('归档'))
    archiveBtn.click()
    await flushUi()
    assert.ok(
      wbCalls.some((c) => c.url === '/creator/videos/9010/comment-watch/items/1800000000000000901/archive' && c.method === 'POST'),
      'archive button must call archive endpoint for playerReplied item'
    )
    assert.equal(
      wbCalls.some((c) => c.url.endsWith('/dismiss')),
      false,
      'archive button must never call dismiss endpoint'
    )
    const archiveToastText = root.querySelector('.wb-toast-stack')?.textContent || ''
    assert.match(archiveToastText, /已移入已处理（播放页已回）/)
    assert.equal(archiveToastText.includes('可撤销'), false, 'archive receipt toast must not be an undo toast')

    await origWbPush('/platform/comment-watch/9010')
    await flushUi()

    await origWbPush('/platform/comment-watch/not-a-number')
    await flushUi()
    assert.ok(
      wbNav.some((n) => n.op === 'replace' && n.to?.path === '/platform/comment' && n.to?.query?.tab === 'watch'),
      'invalid videoId param update must redirect back to watch center'
    )
    app.unmount()
    app = null
  } finally {
    if (app) app.unmount()
    globalThis.BroadcastChannel = savedBC
    if (origStorageDesc) Object.defineProperty(globalThis, 'localStorage', origStorageDesc)
    else delete globalThis.localStorage
    env.restore()
  }
})

test('localStorage fallback emits distinct monotonic values within the same millisecond', () => {
  const savedBC = globalThis.BroadcastChannel
  const origStorageDesc = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  const savedDateNow = Date.now
  try {
    const written = []
    globalThis.BroadcastChannel = undefined
    Object.defineProperty(globalThis, 'localStorage', {
      configurable: true,
      value: {
        setItem(_k, v) { written.push(v) },
        getItem() { return null },
        removeItem() {},
      },
    })
    Date.now = () => 1766000000000
    const syncApi = loadApiModule(() => Promise.resolve({ code: 200, data: {} }))
    syncApi.notifyCommentWatchUpdated()
    syncApi.notifyCommentWatchUpdated()
    assert.equal(written.length, 2)
    assert.notEqual(written[0], written[1], 'same-ms localStorage fallback notifications must carry distinct monotonic values')
  } finally {
    Date.now = savedDateNow
    globalThis.BroadcastChannel = savedBC
    if (origStorageDesc) Object.defineProperty(globalThis, 'localStorage', origStorageDesc)
    else delete globalThis.localStorage
  }
})

test('CommentWatchPage handles unauth/unavailable states, ?tab= mid-load switch, failed playerReplied expand/archive, error resync, zero cross-tab echo, skip labels and undoingKeys guard', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  let watchUpdatedEvents = 0
  const onWatchUpdated = () => { watchUpdatedEvents += 1 }
  try {
    let availableFlag = true
    let deferInitialGet = null
    let pendingCountState = 3
    let failSendSingle = false
    let failDismissSingle = false
    let undoDeferred = null
    const getCalls = []
    const dismissCalls = []
    const archiveCalls = []
    window.addEventListener('echoframe:watch-updated', onWatchUpdated)

    const longReply = '这是作者在播放页直接写的一段超过八十字的详细回复，用于验证失败队列中播放页已回复记录同样支持展开与收起完整回复正文并且保留归档按钮以及禁用底部编辑发送栏的能力验证内容。'
    const batchGraceIso = new Date(Date.now() + 9500).toISOString()

    const makePageData = (tab) => ({
      available: availableFlag,
      videoTitle: '工作台回归视频',
      published: true,
      state: 'ACTIVE',
      endsAt: new Date(Date.now() + 24 * 3600000).toISOString(),
      activeTab: tab === 'auto' ? 'failed' : tab,
      counts: { failed: 1, manual: 1, draft: 2, history: 0, pending: 0, chat: 0 },
      activeBatches:
        tab === 'draft'
          ? [{ batchKey: batchGraceIso, graceEndsAt: batchGraceIso, commentIds: ['1800000000000009001'], count: 1 }]
          : [],
      hasMore: false,
      page: 1,
      items:
        tab === 'failed' || tab === 'auto'
          ? [
              {
                commentId: '1800000000000008001',
                content: '这台设备续航怎么样？',
                state: 'FAILED',
                category: 'SUGGESTED',
                draft: '续航大约八小时',
                failReason: '上游超时',
                authorNickname: '测试粉A',
                createdAt: '2026-12-18T10:00:00Z',
                playerReplied: true,
                playerReplyText: longReply,
                playerReplyAt: '2026-12-18T10:02:00Z',
              },
            ]
          : tab === 'manual'
          ? [
              {
                commentId: '1800000000000008002',
                content: '请问镜头口径是多少？',
                state: 'REVIEW',
                category: 'MANUAL',
                primaryReason: 'QUESTION',
                authorNickname: '测试粉B',
                createdAt: '2026-12-18T10:05:00Z',
                playerReplied: false,
              },
            ]
          : [
              {
                commentId: '1800000000000008003',
                content: '剪辑节奏很舒服！',
                state: 'REVIEW',
                category: 'SUGGESTED',
                draft: '谢谢喜欢！',
                authorNickname: '测试粉C',
                createdAt: '2026-12-18T10:06:00Z',
                playerReplied: false,
              },
              {
                commentId: '1800000000000008004',
                content: '学到了很多！',
                state: 'REVIEW',
                category: 'SUGGESTED',
                draft: '感谢支持！',
                authorNickname: '测试粉D',
                createdAt: '2026-12-18T10:07:00Z',
                playerReplied: false,
              },
            ],
    })

    const api = loadApiModule((cfg) => {
      if (cfg.url === '/creator/videos/9020/comment-watch' && cfg.method === 'GET') {
        getCalls.push({ tab: cfg.params?.tab, pendingCountState })
        if (deferInitialGet) {
          const holder = deferInitialGet
          deferInitialGet = null
          return new Promise((resolve, reject) => {
            holder.resolve = resolve
            holder.reject = reject
            cfg.signal?.addEventListener('abort', () => {
              reject(Object.assign(new Error('Aborted'), { name: 'AbortError' }))
            })
          })
        }
        const pageData = makePageData(cfg.params?.tab || 'auto')
        pageData.counts.manual = pendingCountState
        return Promise.resolve({ code: 200, data: pageData })
      }
      if (cfg.url.endsWith('/approve') && cfg.method === 'POST') {
        if (failSendSingle) {
          failSendSingle = false
          return Promise.reject('并发冲突：该评论状态已变化')
        }
        return Promise.resolve({ code: 200, data: true })
      }
      if (cfg.url.endsWith('/dismiss') && cfg.method === 'POST') {
        dismissCalls.push(cfg.url)
        if (failDismissSingle) {
          failDismissSingle = false
          return Promise.reject('忽略冲突：评论已归档')
        }
        return Promise.resolve({ code: 200, data: true })
      }
      if (cfg.url.endsWith('/archive') && cfg.method === 'POST') {
        archiveCalls.push(cfg.url)
        return Promise.resolve({ code: 200, data: true })
      }
      if (cfg.url === '/creator/videos/9020/comment-watch/batch-approve' && cfg.method === 'POST') {
        return Promise.resolve({
          code: 200,
          data: {
            queuedCount: 0,
            queuedIds: [],
            graceEndsAt: batchGraceIso,
            skippedItems: [
              { commentId: '1800000000000008003', reason: 'ALREADY_QUEUED' },
              { commentId: '1800000000000008004', reason: 'STATE_CHANGED' },
            ],
          },
        })
      }
      if (cfg.url === '/creator/videos/9020/comment-watch/batch-undo' && cfg.method === 'POST') {
        return new Promise((resolve) => {
          undoDeferred = { resolve }
        })
      }
      return Promise.resolve({ code: 200, data: {} })
    })

    const wbUser = Vue.reactive({ isLogin: false, user: {} })
    const CommentWatchPage = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      '@/store/user': { useUserStore: () => wbUser },
      '@/api/commentWatch': api,
    })
    const router = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/', component: { render: () => Vue.h('div', 'home') } },
        { path: '/platform/comment', name: 'CommentManage', component: { render: () => Vue.h('div', 'portal') } },
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: CommentWatchPage, props: true },
      ],
    })
    await router.push('/platform/comment-watch/9020')
    await router.isReady()
    const root = document.getElementById('root')
    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(router)
    app.mount(root)
    await flushUi()

    // 1. Unauthenticated renders role="alert" + 返回首页
    assert.ok(root.querySelector('.wb-state-box[role="alert"]'))
    assert.match(root.querySelector('.wb-state-box[role="alert"]').textContent, /返回首页/)

    // 2. Unavailable renders 返回评论管理 button navigating to /platform/comment
    availableFlag = false
    wbUser.isLogin = true
    wbUser.user = { userId: '1888888888888888001' }
    await flushUi()
    const backPortalBtn = Array.from(root.querySelectorAll('.wb-unavailable-box button')).find((b) =>
      b.textContent.includes('返回评论管理')
    )
    assert.ok(backPortalBtn, 'unavailable workbench must offer 返回评论管理 button')
    backPortalBtn.click()
    await flushUi()
    assert.equal(router.currentRoute.value.path, '/platform/comment')

    // 3. ?tab= route change during initial in-flight load (before data arrives) takes effect immediately
    availableFlag = true
    const initHolder = {}
    deferInitialGet = initHolder
    await router.push('/platform/comment-watch/9020')
    await Vue.nextTick()
    assert.equal(getCalls.at(-1)?.tab, 'auto')
    await router.push('/platform/comment-watch/9020?tab=draft')
    await flushUi()
    assert.equal(getCalls.at(-1)?.tab, 'draft', '?tab= query update during initial load must switch requestedTab without waiting for data.available')
    assert.equal(root.querySelector('.queue-btn[aria-pressed="true"]')?.textContent.includes('待确认'), true)

    // 4. Failed queue playerReplied row: .reply-inline-bar buttons stay disabled, .expand-reply-btn expands text, .archive-replied-btn dismisses
    root.querySelectorAll('.queue-btn')[0].click()
    await flushUi()
    const failedRow = root.querySelector('.comment-row')
    assert.ok(failedRow)
    for (const btn of failedRow.querySelectorAll('.reply-inline-bar button')) {
      assert.equal(btn.disabled, true, 'failed queue playerReplied row must keep .reply-inline-bar buttons disabled')
    }
    const expandBtn = failedRow.querySelector('.player-reply-box .expand-reply-btn')
    assert.ok(expandBtn, 'failed queue playerReplied >80-char row must render .expand-reply-btn')
    assert.equal(expandBtn.getAttribute('aria-expanded'), 'false')
    expandBtn.click()
    await flushUi()
    assert.equal(expandBtn.getAttribute('aria-expanded'), 'true')
    assert.ok(failedRow.querySelector('.player-reply-box').textContent.includes('能力验证内容'))

    const failedArchiveBtn = failedRow.querySelector('.player-reply-box .archive-replied-btn')
    assert.ok(failedArchiveBtn && !failedArchiveBtn.disabled)
    failedArchiveBtn.click()
    await flushUi()
    assert.ok(archiveCalls.some((u) => u.endsWith('/items/1800000000000008001/archive')))
    assert.equal(dismissCalls.some((u) => u.endsWith('/1800000000000008001/dismiss')), false)

    // 5. sendSingleItem & dismissSingleItem failures both emit watch-updated AND trigger quiet reload
    root.querySelectorAll('.queue-btn')[1].click()
    await flushUi()
    const replyInput = root.querySelector('.comment-row .reply-input')
    replyInput.value = '58mm 滤镜口径'
    replyInput.dispatchEvent(new Event('input'))
    await flushUi()
    assert.equal(root.querySelector('.comment-row .char-counter-inline')?.textContent.trim(), '9/500', 'manual reply char counter must update reactively on input')
    const getsBeforeSendFail = getCalls.length
    const eventsBeforeSendFail = watchUpdatedEvents
    failSendSingle = true
    const sendBtn = Array.from(root.querySelectorAll('.comment-row .reply-inline-bar button')).find((b) => b.textContent.trim() === '发送')
    assert.ok(sendBtn, 'manual row must render 发送 button')
    assert.equal(sendBtn.disabled, false, '发送 button must be enabled after input')
    sendBtn.click()
    await flushUi()
    assert.equal(failSendSingle, false, 'approve endpoint must have been invoked by sendSingleItem')
    assert.equal(getCalls.length, getsBeforeSendFail + 1, 'sendSingleItem failure must trigger quiet reload')
    assert.ok(watchUpdatedEvents > eventsBeforeSendFail, 'sendSingleItem failure must emit watch-updated')

    const getsBeforeDismissFail = getCalls.length
    const eventsBeforeDismissFail = watchUpdatedEvents
    failDismissSingle = true
    Array.from(root.querySelectorAll('.comment-row .reply-inline-bar button')).find((b) => b.textContent.trim() === '忽略').click()
    await flushUi()
    assert.equal(getCalls.length, getsBeforeDismissFail + 1, 'dismissSingleItem failure must trigger quiet reload')
    assert.ok(watchUpdatedEvents > eventsBeforeDismissFail, 'dismissSingleItem failure must emit watch-updated')

    // 6. Cross-tab broadcast triggers quiet load with notifyOnPollChange=false -> NO echo event even when pending count changed!
    pendingCountState = 1
    const getsBeforeBroadcast = getCalls.length
    const eventsBeforeBroadcast = watchUpdatedEvents
    window.dispatchEvent(new CustomEvent('echoframe:watch-updated'))
    await flushUi()
    assert.equal(getCalls.length, getsBeforeBroadcast + 1, 'external broadcast must trigger quiet reload')
    assert.equal(
      watchUpdatedEvents,
      eventsBeforeBroadcast + 1,
      'quiet reload triggered by cross-tab broadcast must NOT re-emit an echo watch-updated event'
    )

    // 7. batchApprove skip receipt renders ALREADY_QUEUED & STATE_CHANGED, and undoingKeys guards write actions
    root.querySelectorAll('.queue-btn')[2].click()
    await flushUi()
    const selectAllCb = root.querySelector('.wb-command-bar input[type="checkbox"]')
    selectAllCb.checked = true
    selectAllCb.dispatchEvent(new Event('change'))
    await flushUi()
    Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) => b.textContent.includes('批量发送')).click()
    await flushUi()
    Array.from(root.querySelectorAll('.confirm-popover button')).find((b) => b.textContent.includes('确认发送')).click()
    await flushUi()
    const toastText = root.querySelector('.wb-toast-stack')?.textContent || ''
    assert.match(toastText, /已在排队中 1/)
    assert.match(toastText, /状态已变更 1/)

    // Trigger in-flight undo on active batch toast -> undoingKeys.size > 0 both visually disables AND blocks write actions
    const undoBtn = Array.from(root.querySelectorAll('.wb-toast-stack .toast-undo button')).find((b) => b.textContent.trim() === '撤销发送')
    assert.ok(undoBtn)
    undoBtn.click()
    await Vue.nextTick()
    assert.ok(undoDeferred)
    const stopBtnDuringUndo = Array.from(root.querySelectorAll('.wb-top-actions button')).find((b) => b.textContent.includes('停止值守'))
    assert.equal(stopBtnDuringUndo.disabled, true, 'undoingKeys.size > 0 must visually disable 停止值守 button')
    const draftInlineBtnsDuringUndo = Array.from(root.querySelectorAll('.comment-row .reply-inline-bar button'))
    assert.ok(draftInlineBtnsDuringUndo.length > 0)
    for (const btn of draftInlineBtnsDuringUndo) {
      assert.equal(btn.disabled, true, 'undoingKeys.size > 0 must visually disable draft row inline write buttons')
    }
    stopBtnDuringUndo.click()
    await flushUi()
    assert.equal(root.querySelector('[aria-labelledby="stop-watch-modal-title"]'), null, 'undoingKeys.size > 0 must block opening stop modal')
    undoDeferred.resolve({ code: 200, data: { revertedCount: 1, alreadySentCount: 0 } })
    await flushUi()
    assert.equal(
      Array.from(root.querySelectorAll('.wb-top-actions button')).find((b) => b.textContent.includes('停止值守'))?.disabled,
      false,
      '停止值守 button must re-enable after undo completes'
    )

  } finally {
    window.removeEventListener('echoframe:watch-updated', onWatchUpdated)
    if (app) app.unmount()
    document.body.style.overflow = ''
    env.restore()
  }
})

test('CommentManagePortal hides reply and enable-watch actions on videoStatus=0/1 and shows gray badges', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  try {
    const api = loadApiModule((cfg) => {
      if (cfg.url === '/creator/comment-watch/videos') {
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            admin: false,
            summary: { activeVideoCount: 0, totalPendingCount: 0, totalFailedCount: 0, totalManualCount: 0, totalDraftCount: 0 },
            items: [],
          },
        })
      }
      if (cfg.url === '/creator/videos') {
        return Promise.resolve({ code: 200, data: { items: [], hasMore: false } })
      }
      if (cfg.url === '/creator/feedback') {
        return Promise.resolve({
          code: 200,
          data: {
            items: [
              { itemId: '9501', videoId: '2501', title: '已下架稿件', content: '还能买吗', nickname: '观众A', createdAt: '2026-12-18T08:00:00Z', videoStatus: 0, watchState: 'NONE' },
              { itemId: '9502', videoId: '2502', title: '审核中稿件', content: '什么时候更', nickname: '观众B', createdAt: '2026-12-18T08:01:00Z', videoStatus: 1, watchState: 'NONE' },
              { itemId: '9503', videoId: '2503', title: '已公开稿件', content: '讲得不错', nickname: '观众C', createdAt: '2026-12-18T08:02:00Z', videoStatus: 2, watchState: 'NONE' },
            ],
            hasMore: false,
          },
        })
      }
      return Promise.resolve({ code: 200, data: {} })
    })

    const userState = Vue.reactive({ isLogin: true, user: { userId: '101' } })
    const CommentManagePortal = loadVueSfc('../src/views/platform/children/CommentManagePortal.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      'element-plus': { ElMessage: { success() {}, error() {} } },
      '@/store/user': { useUserStore: () => userState },
      '@/lib/media': { mediaUrl: (v) => v },
      '@/api/commentWatch': api,
    })
    const router = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/platform/comment', name: 'CommentManage', component: CommentManagePortal },
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: { render: () => Vue.h('div', 'wb') } },
        { path: '/platform/manuscripts', component: { render: () => Vue.h('div', 'ms') } },
      ],
    })
    await router.push('/platform/comment')
    await router.isReady()

    const root = document.getElementById('root')
    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(router)
    app.mount(root)
    await flushUi()

    const rows = Array.from(root.querySelectorAll('tbody tr'))
    assert.equal(rows.length, 3)

    // videoStatus=0 (已下架)
    assert.match(rows[0].textContent, /已下架/)
    const r0Btns = Array.from(rows[0].querySelectorAll('button')).map((b) => b.textContent.trim())
    assert.equal(r0Btns.includes('回复'), false, 'unpublished video row must hide 回复')
    assert.equal(r0Btns.includes('开启值守'), false, 'unpublished video row must hide 开启值守')

    // videoStatus=1 (审核中)
    assert.match(rows[1].textContent, /审核中/)
    const r1Btns = Array.from(rows[1].querySelectorAll('button')).map((b) => b.textContent.trim())
    assert.equal(r1Btns.includes('回复'), false, 'reviewing video row must hide 回复')
    assert.equal(r1Btns.includes('开启值守'), false, 'reviewing video row must hide 开启值守')

    // videoStatus=2 (已公开)
    const r2Btns = Array.from(rows[2].querySelectorAll('button')).map((b) => b.textContent.trim())
    assert.equal(r2Btns.includes('回复'), true, 'published video row must show 回复')
    assert.equal(r2Btns.includes('开启值守'), true, 'published video row must show 开启值守')
  } finally {
    if (app) app.unmount()
    env.restore()
  }
})

test('CommentWatchPage supports archive across queues, hidePlayerReplied toggles and non-exclusive error banners', async () => {
  const env = installDomEnv()
  const root = document.getElementById('root')
  let app = null
  const savedBC = globalThis.BroadcastChannel
  try {
    const requests = []
    let failGetOnce = false
    let failArchiveOnce = false
    const api = loadApiModule((cfg) => {
      requests.push({ url: cfg.url, method: cfg.method, params: cfg.params, data: cfg.data })
      if (cfg.url === '/creator/videos/9550/comment-watch' && cfg.method === 'GET') {
        if (failGetOnce) {
          failGetOnce = false
          return Promise.reject('列表刷新失败')
        }
        const tab = cfg.params.tab === 'auto' ? 'failed' : cfg.params.tab
        const hide = Boolean(cfg.params.hidePlayerReplied)
        const baseItem = (id, state, category) => ({
          commentId: id,
          content: `评论 ${id}`,
          state,
          category,
          draft: category === 'SUGGESTED' ? '谢谢支持！' : null,
          failReason: state === 'FAILED' ? '超时' : null,
          authorNickname: `用户${id}`,
          createdAt: '2026-12-18T10:00:00Z',
          playerReplied: true,
          playerReplyText: '播放页已回过啦',
          playerReplyAt: '2026-12-18T10:05:00Z',
        })
        const items =
          hide
            ? []
            : tab === 'failed'
            ? [baseItem('11', 'FAILED', 'SUGGESTED')]
            : tab === 'manual'
            ? [baseItem('12', 'REVIEW', 'MANUAL')]
            : tab === 'draft'
            ? [baseItem('13', 'REVIEW', 'SUGGESTED')]
            : []
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            videoTitle: '工作台综合回归',
            published: true,
            state: 'ACTIVE',
            endsAt: new Date(Date.now() + 18 * 3600000).toISOString(),
            activeTab: tab,
            counts: { failed: 0, manual: 0, draft: 0, history: 0, pending: 0, chat: 0, playerReplied: 3 },
            activeBatches: [],
            hasMore: false,
            page: 1,
            items,
          },
        })
      }
      if (cfg.url.endsWith('/archive') && cfg.method === 'POST') {
        if (failArchiveOnce) {
          failArchiveOnce = false
          return Promise.reject('归档失败：请刷新重试')
        }
        return Promise.resolve({ code: 200, data: true })
      }
      return Promise.resolve({ code: 200, data: {} })
    })

    const wbUser = Vue.reactive({ isLogin: true, user: { userId: '101' } })
    const CommentWatchPage = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue,
      'vue-router': VueRouter,
      '@/store/user': { useUserStore: () => wbUser },
      '@/api/commentWatch': api,
    })
    const router = VueRouter.createRouter({
      history: VueRouter.createMemoryHistory(),
      routes: [
        { path: '/platform/comment', name: 'CommentManage', component: { render: () => Vue.h('div', 'portal') } },
        { path: '/platform/comment-watch/:videoId', name: 'CommentWatch', component: CommentWatchPage, props: true },
      ],
    })
    await router.push('/platform/comment-watch/9550?tab=failed')
    await router.isReady()

    const root = document.getElementById('root')
    app = Vue.createApp({ render: () => Vue.h(VueRouter.RouterView) })
    app.use(router)
    app.mount(root)
    await flushUi()

    // top pill displays 另有 3 条播放页已回 and failed/manual/draft all expose hidePlayerReplied toggle
    assert.match(root.querySelector('.wb-command-bar').textContent, /另有 3 条播放页已回/)

    // Toggle hidePlayerReplied on failed queue
    const failedHideBtn = Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) =>
      b.textContent.includes('隐藏已回')
    )
    assert.ok(failedHideBtn, 'failed queue must show 隐藏已回 button')
    failedHideBtn.click()
    await flushUi()
    assert.equal(requests.at(-1).params.tab, 'failed')
    assert.equal(requests.at(-1).params.hidePlayerReplied, true)
    assert.match(root.querySelector('.empty-state-box').textContent, /已隐藏播放页已回复记录/)
    // Show replied back
    Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) => b.textContent.includes('显示已回')).click()
    await flushUi()

    // archive on failed queue calls /archive and emits non-undo receipt
    root.querySelector('.archive-replied-btn').click()
    await flushUi()
    assert.ok(requests.some((r) => r.url === '/creator/videos/9550/comment-watch/items/11/archive' && r.method === 'POST'))
    assert.equal(requests.some((r) => r.url.endsWith('/dismiss')), false)
    assert.match(root.querySelector('.wb-toast-stack').textContent, /已移入已处理（播放页已回）/)
    assert.equal(root.querySelector('.wb-toast-stack').textContent.includes('可撤销'), false)

    // Switch to manual & archive
    root.querySelectorAll('.queue-btn')[1].click()
    await flushUi()
    assert.ok(Array.from(root.querySelectorAll('.wb-command-bar button')).some((b) => b.textContent.includes('隐藏已回')))
    root.querySelector('.archive-replied-btn').click()
    await flushUi()
    assert.ok(requests.some((r) => r.url === '/creator/videos/9550/comment-watch/items/12/archive' && r.method === 'POST'))

    // Switch to draft & verify hidePlayerReplied toggle + archive
    root.querySelectorAll('.queue-btn')[2].click()
    await flushUi()
    const draftHideBtn = Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) =>
      b.textContent.includes('隐藏已回')
    )
    assert.ok(draftHideBtn, 'draft queue must show 隐藏已回 button')
    draftHideBtn.click()
    await flushUi()
    assert.equal(requests.at(-1).params.tab, 'draft')
    assert.equal(requests.at(-1).params.hidePlayerReplied, true)
    Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) => b.textContent.includes('显示已回')).click()
    await flushUi()
    const draftArchiveBtn = root.querySelector('.archive-replied-btn')
    assert.ok(draftArchiveBtn, 'draft queue must render archive button on playerReplied item 13')
    const reqCountBeforeDraftArchive = requests.length
    draftArchiveBtn.click()
    await flushUi()
    assert.ok(
      requests.slice(reqCountBeforeDraftArchive).some(
        (r) => r.url === '/creator/videos/9550/comment-watch/items/13/archive' && r.method === 'POST'
      ),
      'clicking archive on draft item 13 must POST /items/13/archive'
    )

    // loadError and actionError render simultaneously (not mutually exclusive) + red error toast card
    // Switch to manual (hidePlayerReplied=false), then fail reload on toggle so manual item '12' stays mounted under loadError
    root.querySelectorAll('.queue-btn')[1].click()
    await flushUi()
    failGetOnce = true
    Array.from(root.querySelectorAll('.wb-command-bar button')).find((b) => b.textContent.includes('隐藏已回')).click()
    await flushUi()
    const bannersAfterLoadFail = Array.from(root.querySelectorAll('.wb-error-banner[role="alert"]'))
    assert.equal(bannersAfterLoadFail.length, 1)
    assert.match(bannersAfterLoadFail[0].textContent, /列表刷新失败/)

    // Now archive fails while loadError is STILL present (quiet reload fails too so banner stays)
    failArchiveOnce = true
    failGetOnce = true
    root.querySelector('.archive-replied-btn').click()
    await flushUi()
    const bothBanners = Array.from(root.querySelectorAll('.wb-error-banner[role="alert"]'))
    assert.equal(bothBanners.length, 2, 'loadError and actionError banners must both render simultaneously')
    assert.match(bothBanners[0].textContent, /列表刷新失败/)
    assert.match(bothBanners[1].textContent, /归档失败：请刷新重试/)
    const errToast = root.querySelector('.toast-card.toast-error')
    assert.ok(errToast, 'action error must push a red error toast card')
    assert.equal(errToast.getAttribute('role'), null, 'error toast must not duplicate role="alert" alongside top banner')
    assert.match(errToast.textContent, /归档失败：请刷新重试/)

    root.querySelector('.toast-card.toast-error button[aria-label="关闭错误提示"]').click()
    await flushUi()
    assert.equal(root.querySelector('.toast-card.toast-error'), null)
  } finally {
    if (app) app.unmount()
    globalThis.BroadcastChannel = savedBC
    env.restore()
  }
})

test('cross-tab topic isolation, same-day formatWatchTime and extracted label contracts', () => {
  const api = loadApiModule(() => Promise.resolve({ code: 200, data: {} }))

  // Cross-tab update topic filtering
  const savedWindow = globalThis.window
  const savedCustomEvent = globalThis.CustomEvent
  const savedBC = globalThis.BroadcastChannel
  try {
    const listeners = new Map()
    globalThis.CustomEvent = class {
      constructor(type, init) {
        this.type = type
        this.detail = init?.detail
      }
    }
    globalThis.BroadcastChannel = undefined
    globalThis.window = {
      addEventListener(name, fn) {
        if (!listeners.has(name)) listeners.set(name, new Set())
        listeners.get(name).add(fn)
      },
      removeEventListener(name, fn) {
        listeners.get(name)?.delete(fn)
      },
      dispatchEvent(evt) {
        for (const fn of listeners.get(evt.type) || []) fn(evt)
      },
    }
    let configHits = 0
    let queueHits = 0
    const offConfig = api.subscribeCommentWatchUpdates(() => { configHits += 1 }, { topics: ['config'] })
    const offAll = api.subscribeCommentWatchUpdates(() => { queueHits += 1 })
    api.notifyCommentWatchUpdated('queue')
    assert.equal(configHits, 0)
    assert.equal(queueHits, 1)
    api.notifyCommentWatchUpdated('config')
    assert.equal(configHits, 1)
    assert.equal(queueHits, 2)
    offConfig()
    offAll()
  } finally {
    globalThis.window = savedWindow
    globalThis.CustomEvent = savedCustomEvent
    globalThis.BroadcastChannel = savedBC
  }

  // formatWatchTime shows 今天 HH:mm for same local calendar day (deterministic pinned clock)
  const RealDate = globalThis.Date
  const fixedNow = new RealDate(2026, 5, 15, 12, 5, 0)
  class FixedDate extends RealDate {
    constructor(...args) {
      if (args.length === 0) super(fixedNow.getTime())
      else super(...args)
    }
    static now() {
      return fixedNow.getTime()
    }
  }
  globalThis.Date = FixedDate
  try {
    assert.equal(api.formatWatchTime(fixedNow), '今天 12:05')
  } finally {
    globalThis.Date = RealDate
  }

  const labels = loadJsModule('../src/views/platform/children/commentWatchLabels.js')
  assert.deepEqual(labels.historyStateBadge({ state: 'APPROVED' }), { cls: 'tag-amber', text: '待发送' })
  assert.deepEqual(labels.historyStateBadge({ state: 'SENT', playerReplied: true }), { cls: 'tag-green', text: '播放页已回' })
  assert.deepEqual(labels.historyStateBadge({ state: 'SENT', playerReplied: false }), { cls: 'tag-green', text: '已发送' })
  assert.deepEqual(labels.historyStateBadge({ state: 'RETRACTED', playerReplied: false }), { cls: 'tag-gray', text: '已撤回' })
  assert.ok(labels.HISTORY_FILTERS.some((filter) => filter.id === 'retracted' && filter.label === '已撤回'))
  assert.deepEqual(labels.historyStateBadge({ state: 'DISMISSED', primaryReason: 'AUTO_AT_CHAT' }), { cls: 'tag-gray', text: '自动过滤 · 纯@好友' })
  assert.deepEqual(labels.historyStateBadge({ state: 'DISMISSED', primaryReason: 'FAST_PRAISE_IGNORE' }), { cls: 'tag-gray', text: '自动过滤 · 纯水赞' })
  assert.deepEqual(labels.historyStateBadge({ state: 'INVALID', playerReplied: true }), { cls: 'tag-green', text: '播放页已回' })
  assert.deepEqual(labels.historyStateBadge({ state: 'INVALID', playerReplied: false }), { cls: 'tag-amber', text: '已失效' })

  assert.equal(labels.formatSkipSummary([{ reason: 'DELETED' }, { reason: 'PLAYER_REPLIED' }, { reason: 'UNSAFE_DRAFT' }]), '（已删 1 · 播放页已回 1 · 触发安全拦截 1）')
  assert.deepEqual(labels.manualReasonTags({ category: 'MANUAL', primaryReason: 'NEGATIVE', secondaryReason: 'QUESTION', content: '短评' }).map((t) => t.text), ['负面争议', '含提问'])
  assert.deepEqual(labels.manualReasonTags({ category: 'MANUAL', primaryReason: null, content: '历史项' }).map((t) => t.text), ['历史人工'])
  assert.deepEqual(labels.commentWatchBadge({ videoStatus: 2, watchState: 'NONE' }, { overviewLoaded: false }), { cls: '', text: '' })
  assert.deepEqual(labels.commentWatchBadge({ videoStatus: 2, watchState: 'NONE' }, { overviewLoaded: true, watchAvailable: true }), { cls: 'tag-gray', text: '未开启' })

  const watchSfc = fs.readFileSync(new URL('../src/views/platform/children/CommentWatchPage.vue', import.meta.url), 'utf8')
  assert.match(watchSfc, /另有 \{\{ counts\.playerReplied \}\} 条播放页已回/)
  assert.doesNotMatch(watchSfc, /liveAlertAnnouncement/)

  const portalSfc = fs.readFileSync(new URL('../src/views/platform/children/CommentManagePortal.vue', import.meta.url), 'utf8')
  assert.match(portalSfc, /Promise\.allSettled/)
  assert.match(portalSfc, /暂不可回复/)
  assert.match(portalSfc, /\.portal-tabs-bar\s*\{[^}]*flex-wrap:\s*wrap/)
})

test('archiveWatchItem, storage/BroadcastChannel filtering, dialog Tab focus trap and Portal/WatchPage runtime', async () => {
  const api = loadApiModule((cfg) => Promise.resolve({ code: 200, data: { ok: true, url: cfg.url, method: cfg.method, signalPresent: Boolean(cfg.signal) } }))

    // 1. archiveWatchItem API contract (AbortSignal vs options object)
    const ac = new AbortController()
    const arch1 = await api.archiveWatchItem('1800000000000000010', '1800000000000000099', ac.signal)
    assert.equal(arch1.data.url, '/creator/videos/1800000000000000010/comment-watch/items/1800000000000000099/archive')
    assert.equal(arch1.data.method, 'POST')
    assert.equal(arch1.data.signalPresent, true)
    const arch2 = await api.archiveWatchItem('10', '99', { signal: ac.signal })
    assert.equal(arch2.data.url, '/creator/videos/10/comment-watch/items/99/archive')
    assert.equal(arch2.data.signalPresent, true)

    // 4. Real storage & BroadcastChannel filtering
  const envSub = installDomEnv()
  const savedBC2 = globalThis.BroadcastChannel
  try {
    const channels = []
    class FakeBC {
      constructor(name) {
        this.name = name
        this.onmessage = null
        channels.push(this)
      }
      postMessage(data) {
        for (const ch of channels) {
          if (ch !== this && ch.name === this.name && typeof ch.onmessage === 'function') {
            ch.onmessage({ data })
          }
        }
      }
      close() {}
    }
    globalThis.BroadcastChannel = FakeBC
    const apiSub = loadApiModule(() => Promise.resolve({ code: 200, data: {} }))
    let fired = 0
    const unsub = apiSub.subscribeCommentWatchUpdates(() => { fired += 1 }, { topics: ['config'] })
    try {
      // storage event: null/empty newValue ignored; queue topic ignored; config topic delivered
      window.dispatchEvent(new window.StorageEvent('storage', { key: 'echoframe:comment-watch-updated', newValue: null }))
      window.dispatchEvent(new window.StorageEvent('storage', { key: 'echoframe:comment-watch-updated', newValue: '' }))
      window.dispatchEvent(new window.StorageEvent('storage', { key: 'echoframe:comment-watch-updated', newValue: '123-1-other-queue' }))
      window.dispatchEvent(new window.StorageEvent('storage', { key: 'echoframe:comment-watch-updated', newValue: '123-2-other-config' }))
      assert.equal(fired, 1, 'storage handler must ignore null/empty/other-topic events and accept config')
      // BroadcastChannel: peer with different senderId fires handler
      channels[0].onmessage({ data: { senderId: 'peer-tab-999', topic: 'config', ts: Date.now() } })
      assert.equal(fired, 2, 'BroadcastChannel from another tab must fire handler')
    } finally {
      unsub()
    }
  } finally {
    globalThis.BroadcastChannel = savedBC2
    envSub.restore()
  }

  // 5. Real Tab / Shift+Tab dispatch on trapDialogTabKey skipping elements under hidden / aria-hidden ancestors at FIRST & LAST edges
  const envTrap = installDomEnv()
  try {
    const apiTrap = loadApiModule(() => Promise.resolve({ code: 200, data: {} }))
    const dialog = document.createElement('div')
    const firstHiddenWrap = document.createElement('div')
    firstHiddenWrap.setAttribute('aria-hidden', 'true')
    const btnFirstAriaHidden = document.createElement('button')
    firstHiddenWrap.appendChild(btnFirstAriaHidden)
    const btnA = document.createElement('button')
    btnA.textContent = 'A'
    const btnB = document.createElement('button')
    btnB.textContent = 'B'
    const lastHiddenAncestor = document.createElement('div')
    lastHiddenAncestor.style.display = 'none'
    const btnLastHiddenChild = document.createElement('button')
    lastHiddenAncestor.appendChild(btnLastHiddenChild)
    dialog.append(firstHiddenWrap, btnA, btnB, lastHiddenAncestor)
    document.body.appendChild(dialog)
    btnB.focus()
    const fwdEvt = new window.KeyboardEvent('keydown', { key: 'Tab', cancelable: true })
    apiTrap.trapDialogTabKey(dialog, fwdEvt)
    assert.equal(fwdEvt.defaultPrevented, true)
    assert.equal(document.activeElement, btnA, 'Tab from last visible button must wrap to first visible button, skipping aria-hidden ancestor')

    btnA.focus()
    const backEvt = new window.KeyboardEvent('keydown', { key: 'Tab', shiftKey: true, cancelable: true })
    apiTrap.trapDialogTabKey(dialog, backEvt)
    assert.equal(backEvt.defaultPrevented, true)
    assert.equal(document.activeElement, btnB, 'Shift+Tab from first visible button must wrap to last visible button, skipping display:none ancestor')
  } finally {
    envTrap.restore()
  }

  // 6. CommentWatchPage clearChat/history/undo skippedCount
  const envUi = installDomEnv()
  const root = document.createElement('div')
  document.body.appendChild(root)
  let app = null
  try {
    // 6b. CommentWatchPage: clearChatPreviewItems skips playerReplied, history hides 回复内容 on DISMISSED,
    //     undoDismissToast skippedCount
    let currentTab = 'manual'
    const cwApi = loadApiModule((cfg) => {
      if (cfg.url.endsWith('/batch-undo')) {
        return Promise.resolve({ code: 200, data: { revertedCount: 1, skippedCount: 2, alreadySentCount: 0 } })
      }
      if (cfg.url.endsWith('/batch-dismiss')) {
        return Promise.resolve({ code: 200, data: { dismissedCount: 2, dismissedIds: ['801', '802'] } })
      }
      if (cfg.url.includes('/comment-watch')) {
        const items = currentTab === 'history'
          ? [{ commentId: '901', content: '已忽略评论', state: 'DISMISSED', category: 'MANUAL', primaryReason: 'CHAT', approvedText: '不应显示的草稿', authorNickname: '观众H', createdAt: '2026-12-18T10:00:00Z' }]
          : [
              { commentId: '801', content: '纯闲聊已回', state: 'REVIEW', category: 'MANUAL', primaryReason: 'CHAT', playerReplied: true, playerReplyText: '回过了', authorNickname: '观众A', createdAt: '2026-12-18T10:00:00Z' },
              { commentId: '802', content: '纯闲聊待清', state: 'REVIEW', category: 'MANUAL', primaryReason: 'CHAT', playerReplied: false, authorNickname: '观众B', createdAt: '2026-12-18T10:00:00Z' },
            ]
        return Promise.resolve({
          code: 200,
          data: {
            available: true, videoTitle: '视频十', published: true, state: 'ACTIVE',
            endsAt: new Date(Date.now() + 3600000).toISOString(), activeTab: currentTab,
            counts: { failed: 0, manual: 2, draft: 0, history: 1, pending: 0, chat: 1, playerReplied: 1 },
            activeBatches: [], hasMore: false, page: 1, items,
          },
        })
      }
      return Promise.resolve({ code: 200, data: {} })
    })
    const WatchPage = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue,
      'vue-router': { useRoute: () => Vue.reactive({ params: { videoId: '10' }, query: {} }), useRouter: () => ({ push() {}, replace() { return Promise.resolve() } }) },
      'element-plus': { ElMessage: { success() {}, error() {}, warning() {} } },
      '@/store/user': { useUserStore: () => Vue.reactive({ isLogin: true, user: { userId: '1' } }) },
      '@/api/commentWatch': cwApi,
    })
    app = Vue.createApp(WatchPage, { videoId: '10' })
    app.mount(root)
    await flushUi()
    // Open clear chat modal -> preview must NOT list playerReplied row 801
    const clearChatBtn = [...root.querySelectorAll('button')].find((b) => b.textContent.includes('清闲聊'))
    assert.ok(clearChatBtn, '清闲聊 button should exist')
    clearChatBtn.click()
    await flushUi()
    const previewList = root.querySelector('.dialog-preview-list')?.textContent || ''
    assert.match(previewList, /纯闲聊待清/)
    assert.doesNotMatch(previewList, /纯闲聊已回/, 'clearChatPreviewItems must exclude playerReplied items')
    // Confirm clear chat -> toast shows -> click 撤销 -> verify skippedCount text
    const confirmClearBtn = [...root.querySelectorAll('.dialog-footer button, button')].find((b) => b.textContent.includes('确认忽略这'))
    assert.ok(confirmClearBtn, '确认忽略这 button should exist')
    confirmClearBtn.click()
    await flushUi()
    const undoBtn = [...root.querySelectorAll('.toast-actions button')].find((b) => b.textContent.trim() === '撤销')
    assert.ok(undoBtn, 'dismiss undo toast button should exist')
    undoBtn.click()
    await flushUi()
    const receiptText = root.querySelector('.toast-receipt')?.textContent || ''
    assert.equal(receiptText.includes('1 条已还原'), true, 'undoDismissToast receipt must report 1 条已还原, got: ' + receiptText)
    assert.equal(receiptText.includes('另有 2 条已删除或状态已变更'), true, 'undoDismissToast receipt must report skippedCount=2, got: ' + receiptText)
    // Switch to history -> DISMISSED row must NOT render 回复内容：不应显示的草稿
    currentTab = 'history'
    const histTab = [...root.querySelectorAll('.queue-btn')].find((b) => b.textContent.includes('已处理'))
    assert.ok(histTab, '已处理 tab should exist')
    histTab.click()
    await flushUi()
    assert.doesNotMatch(root.textContent, /回复内容：不应显示的草稿/, 'DISMISSED history row must hide approvedText')
    app.unmount()
    app = null

    // 6c. CommentManagePortal watchAvailable=false hides draft filter and 未开启 badges
    const portalApiOff = loadApiModule((cfg) => {
      if (cfg.url === '/creator/comment-watch/videos') {
        return Promise.resolve({ code: 200, data: { available: false, admin: false, summary: { activeVideoCount: 0, totalPendingCount: 0 }, items: [] } })
      }
      if (cfg.url === '/creator/videos') {
        return Promise.resolve({ code: 200, data: { items: [{ videoId: '10', title: '视频十', status: 2, watchState: 'NONE' }], hasMore: false } })
      }
      if (cfg.url === '/creator/feedback') {
        return Promise.resolve({
          code: 200,
          data: {
            items: [
              { itemId: '1', videoId: '10', title: '视频十', content: '第一条', nickname: '甲', createdAt: '2026-12-18T10:00:00Z', watchState: 'NONE', videoStatus: 2 },
              { itemId: '2', videoId: '10', title: '视频十', content: '第二条', nickname: '乙', createdAt: '2026-12-18T09:00:00Z', watchState: 'NONE', videoStatus: 2 },
            ],
            hasMore: false,
          },
        })
      }
      return Promise.resolve({ code: 200, data: {} })
    })
    const Portal = loadVueSfc('../src/views/platform/children/CommentManagePortal.vue', {
      vue: Vue,
      'vue-router': { useRoute: () => Vue.reactive({ path: '/platform/comment', query: {} }), useRouter: () => ({ push() {}, replace() { return Promise.resolve() } }) },
      'element-plus': { ElMessage: { success() {}, error() {} } },
      '@/store/user': { useUserStore: () => Vue.reactive({ isLogin: true, user: { userId: '1' } }) },
      '@/lib/media': { mediaUrl: (v) => v },
      '@/api/commentWatch': portalApiOff,
    })
    app = Vue.createApp(Portal)
    app.mount(root)
    await flushUi()
    assert.doesNotMatch(root.querySelector('.seg-group')?.textContent || '', /AI 待确认/, 'watchAvailable=false must hide draft filter')
    assert.doesNotMatch(root.querySelector('tbody')?.textContent || '', /未开启/, 'watchAvailable=false must hide 未开启 row badge')
    // Upward quick-reply ref: open row 2 then switch to row 1 -> quickReply input stays usable & Esc inside search doesn't close it
    const replyBtns = [...root.querySelectorAll('tbody button')].filter((b) => b.textContent.trim() === '回复')
    assert.equal(replyBtns.length, 2)
    replyBtns[1].click()
    await flushUi()
    replyBtns[0].click()
    await flushUi()
    const qrInput = root.querySelector('.quick-reply-input')
    assert.ok(qrInput, 'Row 1 quick-reply input should be mounted')
    assert.equal(document.activeElement, qrInput, 'Switching quick-reply upward must focus Row 1 input')
    const searchInput = root.querySelector('.search-input')
    searchInput.dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    await flushUi()
    assert.ok(root.querySelector('.quick-reply-input'), 'Esc inside search input must NOT close unrelated quick-reply')
    app.unmount()
    app = null
  } finally {
    if (app) app.unmount()
    root.remove()
    envUi.restore()
  }
})

test('CommentManagePortal degrades gracefully when overview fails, closes video picker on Tab and targets FAILED tab', async () => {
  const env = installDomEnv()
  const root = document.createElement('div')
  document.body.appendChild(root)
  let app = null
  try {
    const pushedRoutes = []
    let overviewCalls = 0
    const portalApi = loadApiModule((cfg) => {
      if (cfg.url === '/creator/comment-watch/videos') {
        overviewCalls += 1
        if (overviewCalls === 1) {
          return Promise.reject(new Error('模拟概览加载失败'))
        }
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            summary: { activeVideoCount: 1, totalPendingCount: 1, totalFailedCount: 1, totalManualCount: 0, totalDraftCount: 0 },
            items: [{ videoId: '10', title: '视频十', watchState: 'ACTIVE', failedCount: 1, manualCount: 0, draftCount: 0 }],
          },
        })
      }
      if (cfg.url === '/creator/videos') {
        return Promise.resolve({ code: 200, data: { items: [{ videoId: '10', title: '视频十', status: 2 }], hasMore: false } })
      }
      if (cfg.url === '/creator/feedback') {
        return Promise.resolve({
          code: 200,
          data: {
            items: [{
              itemId: '201',
              videoId: '10',
              title: '视频十',
              videoStatus: 2,
              nickname: '观众甲',
              content: '有问题',
              watchState: 'ACTIVE',
              watchItemState: 'FAILED',
              watchCategory: 'MANUAL',
            }],
            hasMore: false,
          },
        })
      }
      return Promise.resolve({ code: 200, data: {} })
    })
    const PortalCmp = loadVueSfc('../src/views/platform/children/CommentManagePortal.vue', {
      vue: Vue,
      'vue-router': {
        useRoute: () => Vue.reactive({ query: {} }),
        useRouter: () => ({ push: (r) => pushedRoutes.push(r), replace: () => Promise.resolve() }),
      },
      'element-plus': { ElMessage: { success() {}, error() {}, warning() {} } },
      '@/lib/media': { mediaUrl: (u) => u || '' },
      '@/store/user': { useUserStore: () => Vue.reactive({ isLogin: true, user: { userId: '1' } }) },
      '@/api/commentWatch': portalApi,
    })
    app = Vue.createApp(PortalCmp)
    app.mount(root)
    await flushUi()
    const bodyRows = root.querySelectorAll('tbody tr')
    assert.equal(bodyRows.length, 1, 'Rejected overview must still render feedback tbody rows')
    assert.doesNotMatch(root.querySelector('.seg-group')?.textContent || '', /AI 待确认/, 'When overview fails, AI 待确认 filter must stay hidden')
    assert.doesNotMatch(root.querySelector('tbody')?.textContent || '', /未开启|开启值守|去值守/, 'When overview fails, watch badges & row CTAs must stay hidden')
    window.dispatchEvent(new window.CustomEvent('echoframe:watch-updated', { detail: { topic: 'queue' } }))
    await flushUi()
    assert.equal(overviewCalls >= 2, true, 'Cross-tab refresh should retry overview')
    // Video picker Tab key on option closes popover & restores focus to trigger
    const pickerBtn = root.querySelector('[aria-label^="按视频筛选"]')
    assert.ok(pickerBtn, 'video picker trigger should exist')
    pickerBtn.click()
    await flushUi()
    assert.equal(pickerBtn.getAttribute('aria-expanded'), 'true', 'picker should open on click')
    const firstOpt = root.querySelector('[role="option"]')
    assert.ok(firstOpt, 'picker option should exist when popover is open')
    const tabEvt = new window.KeyboardEvent('keydown', { key: 'Tab', bubbles: true, cancelable: true })
    firstOpt.dispatchEvent(tabEvt)
    await flushUi()
    assert.equal(tabEvt.defaultPrevented, true, 'Tab key on option must call preventDefault()')
    assert.equal(pickerBtn.getAttribute('aria-expanded'), 'false', 'Tab key on option must close video picker popover')
    assert.equal(document.activeElement, pickerBtn, 'Tab key on option must restore focus to picker trigger')
    // 去值守 on FAILED row routes to tab=failed
    const goWatchBtn = [...root.querySelectorAll('tbody button')].find((b) => b.textContent.includes('去值守'))
    assert.ok(goWatchBtn, '去值守 button should exist on FAILED row')
    goWatchBtn.click()
    await flushUi()
    assert.equal(pushedRoutes.length >= 1, true, '去值守 click must navigate')
    assert.equal(pushedRoutes[pushedRoutes.length - 1]?.query?.tab, 'failed', '去值守 on FAILED row must target tab=failed')
    const watchTabBtn = root.querySelector('#portal-tab-watch')
    assert.ok(watchTabBtn, '#portal-tab-watch should exist')
    watchTabBtn.click()
    await flushUi()
    assert.match(root.querySelector('.watch-queue-header')?.textContent || '', /值守队列/, 'AI 值守中心 must show 值守队列 header')
    const cardCta = root.querySelector('.video-queue-card button')
    assert.match(cardCta?.getAttribute('aria-label') || '', /视频十/, 'Queue card CTA must carry video-specific aria-label')
    app.unmount()
    app = null

    // 4c. CommentManagePortal static contract for 去值守 passing targetTab
    const portalSfc = fs.readFileSync(new URL('../src/views/platform/children/CommentManagePortal.vue', import.meta.url), 'utf8')
    assert.match(portalSfc, /goWatchWorkbench\(row\.videoId,\s*row\.watchItemState === 'FAILED' \|\| row\.watchItemState === 'REVIEW' \? rowWatchTargetTab\(row\) : ''\)/)
  } finally {
    if (app) app.unmount()
    root.remove()
    env.restore()
  }
})

test('CommentManagePortal renders 待发送 badge for APPROVED rows without 去值守 button', async () => {
  const env = installDomEnv()
  const root = document.createElement('div')
  document.body.appendChild(root)
  let app = null
  try {
    // 5. CommentManagePortal: APPROVED renders 待发送 badge and targets history
    const portalPushed = []
    const pApi = loadApiModule((cfg) => {
      if (cfg.url === '/creator/comment-watch/videos') {
        return Promise.resolve({ code: 200, data: { available: true, summary: { activeVideoCount: 1, totalPendingCount: 0 }, items: [] } })
      }
      if (cfg.url === '/creator/videos') {
        return Promise.resolve({ code: 200, data: { items: [{ videoId: '10', title: '视频十', status: 2 }], hasMore: false } })
      }
      if (cfg.url === '/creator/feedback') {
        return Promise.resolve({
          code: 200,
          data: {
            items: [{ itemId: '701', videoId: '10', title: '视频十', videoStatus: 2, nickname: '观众', content: '评论', watchState: 'ACTIVE', watchItemState: 'APPROVED', watchCategory: 'SUGGESTED' }],
            hasMore: false,
          },
        })
      }
      return Promise.resolve({ code: 200, data: {} })
    })
    const Portal = loadVueSfc('../src/views/platform/children/CommentManagePortal.vue', {
      vue: Vue,
      'vue-router': { useRoute: () => Vue.reactive({ query: {} }), useRouter: () => ({ push: (r) => portalPushed.push(r), replace: () => Promise.resolve() }) },
      'element-plus': { ElMessage: { success() {}, error() {}, warning() {} } },
      '@/lib/media': { mediaUrl: (u) => u || '' },
      '@/store/user': { useUserStore: () => Vue.reactive({ isLogin: true, user: { userId: '1' } }) },
      '@/api/commentWatch': pApi,
    })
    app = Vue.createApp(Portal)
    app.mount(root)
    await flushUi()
    assert.match(root.querySelector('tbody')?.textContent || '', /待发送/, 'APPROVED row must display 待发送 badge')
    assert.doesNotMatch(root.querySelector('tbody')?.textContent || '', /去值守/, 'APPROVED handled row must not show 去值守 CTA')
    app.unmount()
    app = null
  } finally {
    if (app) app.unmount()
    root.remove()
    env.restore()
  }
})

test('notifyCommentWatchUpdated survives a throwing localStorage getter', () => {
  const api = loadApiModule(() => Promise.resolve({ code: 200, data: {} }))
  const env = installDomEnv()
  const root = document.createElement('div')
  document.body.appendChild(root)
  let app = null
  const origBroadcast = globalThis.BroadcastChannel
  const origStorageDesc = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  try {
    // 2. notifyCommentWatchUpdated survives throwing localStorage getter
    globalThis.BroadcastChannel = undefined
    Object.defineProperty(globalThis, 'localStorage', {
      configurable: true,
      get() { throw new Error('SecurityError') },
    })
    assert.doesNotThrow(() => api.notifyCommentWatchUpdated('queue'))
    if (origStorageDesc) Object.defineProperty(globalThis, 'localStorage', origStorageDesc)
    else delete globalThis.localStorage
    globalThis.BroadcastChannel = origBroadcast
  } finally {
    if (app) app.unmount()
    globalThis.BroadcastChannel = origBroadcast
    if (origStorageDesc) Object.defineProperty(globalThis, 'localStorage', origStorageDesc)
    else delete globalThis.localStorage
    root.remove()
    env.restore()
  }
})

test('BroadcastChannel closes on postMessage error, preserves localStorage descriptor and restores portal quick-reply focus', async () => {
  const api = loadApiModule(() => Promise.resolve({ code: 200, data: {} }))
  // 2. Static CSS/contract assertions for U2, U3, F1, F2, F3, F4, F5, F6
  const watchSfc = fs.readFileSync(new URL('../src/views/platform/children/CommentWatchPage.vue', import.meta.url), 'utf8')
  assert.match(watchSfc, /focusedBatchKeyBeforeTick/)
  assert.match(watchSfc, /prevFocusedBatchKey/)

  const portalSfc = fs.readFileSync(new URL('../src/views/platform/children/CommentManagePortal.vue', import.meta.url), 'utf8')
  assert.match(portalSfc, /quickReplyWrapRef/)
  assert.match(portalSfc, /if \(actionBusy\.value \|\| deleting\.value\) return;/)
  assert.match(portalSfc, /mutationController = null;/)

  // 3. Runtime check: notifyCommentWatchUpdated closes BroadcastChannel even when postMessage throws
  const origBC = globalThis.BroadcastChannel
  const origLSDesc = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  let closed = false
  try {
    globalThis.BroadcastChannel = class {
      postMessage() { throw new Error('post boom') }
      close() { closed = true }
    }
    api.notifyCommentWatchUpdated('queue')
    assert.equal(closed, true, 'BroadcastChannel must close inside finally even when postMessage throws')
  } finally {
    globalThis.BroadcastChannel = origBC
    if (origLSDesc) Object.defineProperty(globalThis, 'localStorage', origLSDesc)
    else delete globalThis.localStorage
  }

  // 4. Runtime check: localStorage descriptor is preserved identically across tests (no SecurityError leak)
  const descAfter = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  assert.equal(descAfter?.get?.toString().includes('SecurityError') || false, false)

  // 5. Runtime check: portal quick-reply button focus restore (CommentWatchPage multi-batch expiry covered by static assertions above)
  const env = installDomEnv()
  const root = document.createElement('div')
  document.body.appendChild(root)
  let app = null
  let savedSetInterval = globalThis.setInterval
  const intervalCbs = []
  globalThis.setInterval = (cb, ms) => {
    intervalCbs.push({ cb, ms })
    return intervalCbs.length
  }
  const origClearInterval = globalThis.clearInterval
  globalThis.clearInterval = () => {}
  try {
    const portalApi = loadApiModule((cfg) => {
      if (cfg.url === '/creator/comment-watch/videos') {
        return Promise.resolve({ code: 200, data: { available: true, summary: {}, items: [] } })
      }
      if (cfg.url === '/creator/videos') {
        return Promise.resolve({ code: 200, data: { items: [] } })
      }
      if (cfg.url === '/creator/feedback') {
        return Promise.resolve({
          code: 200,
          data: {
            items: portalApi.__deleted
              ? []
              : [{ itemId: '701', videoId: '10', videoStatus: 2, content: '好棒', nickname: '观众', title: '测试稿', watchState: 'ACTIVE' }],
            hasMore: false,
          },
        })
      }
      return Promise.resolve({ code: 200, data: {} })
    })
    portalApi.__deleted = false
    let notifyHandler = null
    portalApi.subscribeCommentWatchUpdates = (h) => { notifyHandler = h; return () => {} }
    const CommentManagePortal = loadVueSfc('../src/views/platform/children/CommentManagePortal.vue', {
      vue: Vue,
      'vue-router': {
        useRoute: () => Vue.reactive({ path: '/platform/comment', query: {} }),
        useRouter: () => ({ push: () => Promise.resolve(), replace: () => Promise.resolve() }),
      },
      'element-plus': { ElMessage: { success() {}, error() {}, warning() {} } },
      '@/store/user': { useUserStore: () => Vue.reactive({ isLogin: true, user: { userId: '1' } }) },
      '@/lib/media': { mediaUrl: (u) => u || '' },
      '@/api/commentWatch': portalApi,
    })
    app = Vue.createApp({ render: () => Vue.h(CommentManagePortal) })
    app.mount(root)
    await flushUi()
    const replyBtn = [...root.querySelectorAll('button')].find((b) => b.textContent.trim() === '回复')
    assert.ok(replyBtn)
    replyBtn.click()
    await flushUi()
    const cancelBtn = root.querySelector('.inline-quick-reply button[aria-label="取消回复"]')
    assert.ok(cancelBtn)
    cancelBtn.focus()
    assert.equal(document.activeElement, cancelBtn)
    portalApi.__deleted = true
    notifyHandler('queue')
    await flushUi()
    assert.notEqual(document.activeElement, document.body, 'Closing quick-reply while button inside wrap holds focus must restore focus')
    app.unmount()
    app = null
  } finally {
    globalThis.setInterval = savedSetInterval
    globalThis.clearInterval = origClearInterval
    if (app) app.unmount()
    root.remove()
    env.restore()
  }
})

test('CommentWatchPage hides stale page preview when chatCount exceeds 200 on the last page', async () => {
  const env = installDomEnv()
  const root = document.createElement('div')
  document.body.appendChild(root)
  const calls = []
  let app = null
  try {
    const api = loadApiModule((cfg) => {
      calls.push({ url: cfg.url, method: cfg.method, data: cfg.data, params: cfg.params })
      if (cfg.url.endsWith('/batch-dismiss') && cfg.method === 'POST') {
        return Promise.resolve({ code: 200, data: { dismissedCount: 200, dismissedIds: [] } })
      }
      if (cfg.url.includes('/comment-watch')) {
        return Promise.resolve({
          code: 200,
          data: {
            available: true,
            videoTitle: '超长闲聊测试视频',
            published: true,
            state: 'ACTIVE',
            endsAt: new Date(Date.now() + 3600000).toISOString(),
            activeTab: 'manual',
            counts: { failed: 0, manual: 300, draft: 0, history: 0, pending: 0, chat: 300, playerReplied: 0 },
            activeBatches: [],
            hasMore: false,
            page: 15,
            items: [
              { commentId: '1002', content: '最旧闲聊分页内容A', state: 'REVIEW', category: 'MANUAL', primaryReason: 'CHAT', playerReplied: false, authorNickname: '早期观众甲', createdAt: '2026-12-01T10:00:00Z' },
              { commentId: '1001', content: '最旧闲聊分页内容B', state: 'REVIEW', category: 'MANUAL', primaryReason: 'CHAT', playerReplied: false, authorNickname: '早期观众乙', createdAt: '2026-12-01T09:59:00Z' },
            ],
          },
        })
      }
      return Promise.resolve({ code: 200, data: {} })
    })
    const WatchPage = loadVueSfc('../src/views/platform/children/CommentWatchPage.vue', {
      vue: Vue,
      'vue-router': { useRoute: () => Vue.reactive({ params: { videoId: '999' }, query: { queue: 'manual', page: '15' } }), useRouter: () => ({ push() {}, replace() { return Promise.resolve() } }) },
      'element-plus': { ElMessage: { success() {}, error() {}, warning() {} } },
      '@/store/user': { useUserStore: () => Vue.reactive({ isLogin: true, user: { userId: '1' } }) },
      '@/api/commentWatch': api,
    })
    app = Vue.createApp(WatchPage, { videoId: '999' })
    app.mount(root)
    await flushUi()

    const clearChatBtn = [...root.querySelectorAll('.wb-command-bar button')].find((b) =>
      b.textContent.includes('清闲聊')
    )
    assert.ok(clearChatBtn, '清闲聊 button should exist')
    assert.equal(clearChatBtn.textContent.trim(), '清闲聊 (300)')
    clearChatBtn.click()
    await flushUi()

    const chatModal = root.querySelector('.clear-chat-modal')
    assert.ok(chatModal)
    assert.equal(chatModal.querySelector('.dialog-preview-list'), null, 'Preview list must be hidden when chatCount > 200')
    assert.doesNotMatch(chatModal.textContent, /最旧闲聊分页内容A/)
    assert.doesNotMatch(chatModal.textContent, /最旧闲聊分页内容B/)
    assert.match(chatModal.querySelector('#clear-chat-modal-title').textContent, /一键忽略最新 200 条纯闲聊？/)
    assert.match(chatModal.textContent, /本次将忽略最新 200 条符合条件的闲聊/)
    assert.match(chatModal.textContent, /剩余 100 条/)

    const confirmBtn = [...chatModal.querySelectorAll('button')].find((b) =>
      b.textContent.includes('确认忽略最新 200 条')
    )
    assert.ok(confirmBtn, 'Confirm button should reference latest 200')
    confirmBtn.click()
    await flushUi()
    const clearCall = calls.find((c) => c.url.endsWith('/batch-dismiss') && c.method === 'POST')
    assert.ok(clearCall)
    assert.deepEqual(clearCall.data, { dismissChatAll: true })
    app.unmount()
    app = null
  } finally {
    if (app) app.unmount()
    root.remove()
    env.restore()
  }
})
