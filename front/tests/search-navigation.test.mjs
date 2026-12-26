import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { effectScope, nextTick, reactive } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import { useSearchResults } from '../src/composables/useSearchResults.mjs'

const source = path => fs.readFileSync(new URL('../src/' + path, import.meta.url), 'utf8')
const searchApi = new Function('request', source('api/user.js').replace(/^import .*$/gm, '').replace(/^export /gm, '')
  + '\nreturn { fetchSearchVideo, fetchSearchUser }')

test('the two live search endpoints independently return video and user results in the Pages demo', async () => {
  const visitor = { userId: '1', nickname: 'A&B' }
  const catalog = [{ title: 'C++', file: 'videos/demo.mp4', category: '教程' }]
  const adapter = new Function('catalog', 'visitor', 'require', source('pages/site.js')
    .replace(/^import .*$/gm, '').replace(/^export /gm, '') + '\nreturn demoAdapter')(catalog, visitor, path => path)
  const api = searchApi(async config => (await adapter(config)).data)
  const [videos, users, empty] = await Promise.all([
    api.fetchSearchVideo('C++'), api.fetchSearchUser('A&B'), api.fetchSearchUser('C++'),
  ])
  assert.deepEqual(videos.data.map(video => video.title), ['C++'])
  assert.deepEqual(users.data, [visitor])
  assert.deepEqual(empty.data, [])
})

function component(path, bindings) {
  const script = source(path).split('<script>')[1].split('</script>')[0]
    .replace(/^import .*$/gm, '').replace('export default', 'return')
  return new Function(...Object.keys(bindings), script)(...Object.values(bindings))
}

for (const type of ['Video', 'User']) {
  test(type + ' search ignores late results, errors and completions after disposal', async t => {
    const calls = []
    const request = config => new Promise((resolve, reject) => calls.push({ ...config, resolve, reject }))
    const api = searchApi(request)
    const page = component('views/search/children/Search' + type + '.vue',
      { ...api, useSearchResults, VideoCard: {}, VAvatar: {} })
    const props = reactive({ keyword: 'C++' })
    const scope = effectScope()
    t.after(() => scope.stop())
    const state = scope.run(() => page.setup(props))
    const list = state[type.toLowerCase() + 'List']
    const change = async value => { props.keyword = value; await nextTick() }
    assert.equal(calls[0].url, '/search/' + type.toLowerCase())
    assert.equal(calls[0].params.keyword, 'C++')
    await change('B')
    assert.equal(calls[0].signal.aborted, true)
    calls[1].resolve({ code: 200, data: ['B'] })
    await nextTick()
    calls[0].resolve({ code: 200, data: ['old'] })
    await nextTick()
    assert.deepEqual(list.value, ['B'])
    assert.equal(state.loading.value, false)

    await change('C')
    await change('D')
    calls[2].reject(new Error('stale'))
    await nextTick()
    assert.equal(state.loading.value, true)
    calls[3].resolve({ code: 60000, data: ['invalid'] })
    await nextTick()
    assert.deepEqual(list.value, [])
    assert.equal(state.loading.value, false)

    const log = t.mock.method(console, 'error', () => {})
    await change('offline')
    calls[4].reject(new Error('network'))
    await nextTick()
    assert.equal(log.mock.callCount(), 1)
    assert.equal(state.loading.value, false)
    await change('retry')
    await change('')
    assert.equal(calls[5].signal.aborted, true)
    assert.equal(calls.length, 6)
    assert.equal(state.loading.value, false)
    await change('last')
    scope.stop()
    assert.equal(calls[6].signal.aborted, true)
    calls[6].resolve({ code: 200, data: ['late'] })
    await nextTick()
    assert.deepEqual(list.value, [])
  })
}

test('search, history, category changes and links round-trip literal keywords through Vue Router', () => {
  const router = createRouter({ history: createMemoryHistory(), routes:
    ['/search', '/search/video', '/search/user'].map(path => ({ path, component: {} })) })
  let route = router.resolve('/search')
  const history = []
  const input = component('components/search/SearchInput.vue', { mapState() {}, mapActions() {}, useSearchStore: {} })
  const tabs = component('views/search/SearchIndex.vue', { HeaderBar: {}, SearchInput: {} })
  let opened
  const header = component('components/headerBar/HeaderBar.vue', {
    mapState() {}, mapActions() {}, useSearchStore: {}, useUserStore: {}, useVideoStore: {},
    HistoryMenu: {}, VPopover: {}, LoginRegister: {}, VideoSmallCard: {},
    window: { open(href) { opened = href } },
  })
  const tagHref = source('views/detail/VideoDetail.vue').match(/:href="([^"]+)"\s+target="_blank"\s+class="tag-link"/)[1]
  const link = new Function('$router', 'item', 'return ' + tagHref)
  const vm = { ...input.methods, ...tabs.methods, get $route() { return route },
    $router: { push(to) { route = router.resolve(router.resolve(to).href) } },
    addHistory: value => history.push(value) }
  for (const keyword of ['C++', 'C#', 'A&B', '中文 + 空格?#=%2B/😀']) {
    header.methods.goSearch.call({ ...header.methods, $router: router, searchInput: keyword, addHistory() {} })
    assert.deepEqual(router.resolve(opened).query, { keyword })
    assert.deepEqual(router.resolve(link(router, keyword)).query, { keyword })
    vm.input = '  ' + keyword + '  '
    vm.goSearch()
    assert.equal(route.path, '/search/video')
    assert.deepEqual(route.query, { keyword })
    assert.equal(history.at(-1), keyword)
    vm.keyword = keyword
    vm.changeNav('/search/user')
    assert.deepEqual(route.query, { keyword })
    vm.clickItemToSearch(keyword)
    assert.equal(route.path, '/search/user')
    assert.deepEqual(route.query, { keyword })
    vm.changeNav('/search/video')
    assert.deepEqual(route.query, { keyword })
  }
  input.watch.keyword.call(vm, 'C#')
  assert.equal(vm.input, 'C#')
  vm.input = '  '
  vm.goSearch()
  assert.equal(route.path, '/search')
  assert.equal(history.length, 8)
})
