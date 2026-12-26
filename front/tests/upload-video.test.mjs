import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { uploadVideo, postUploadPart, CHUNK_BYTES } from '../src/lib/upload-video.mjs';
import { randomUUID } from 'node:crypto';

function submissionFixture(locks = { request: (_, action) => action() }, indexedDB) {
  const vue = fs.readFileSync(new URL('../src/views/platform/children/uploadChildren/VideoUpload.vue', import.meta.url), 'utf8');
  assert.match(vue, /<button[^>]+:disabled="submitting"[^>]+@click="submit"/);
  const script = vue.split('<script>')[1].split('</script>')[0].replace(/^import .*$/gm, '').replace('export default', 'return');
  const calls = [], counts = [], errors = [], values = new Map();
  const storage = { getItem: key => values.get(key) ?? null, setItem: (key, id) => values.set(key, id), removeItem: key => values.delete(key) };
  const send = (data, token) => new Promise((resolve, reject) => calls.push({
    data, id: data.get('submissionId'), token, fail: reject, finish: () => resolve({ code: 200, data: true }),
  }));
  const noop = () => {};
  const messages = { success: noop, error: text => errors.push(text), warning: text => errors.push(text) };
  const dialog = { confirm: async () => true };
  const component = new Function('navigator', 'indexedDB', 'submitFile', 'generateUUID', 'ElMessage', 'ElMessageBox', 'localStorage',
    'uploadVideo', 'uploadApi', 'mapState', 'mapActions', 'useUserStore', 'useVideoStore', 'TagInput', script)(
    { locks }, indexedDB, send, randomUUID, messages, dialog, storage, uploadVideo,
    { start: async () => ({ status: 'COMPLETE', fileUrl: 'media' }) }, noop, noop);
  const mount = async (userId = '1', hash = 'a') => {
    const vm = { ...component.data(), ...component.methods, $emit: noop, user: { userId, token: 'token-' + userId },
      updateVideoCount: token => counts.push(token), selectedVideo: file(1), fileHash: hash.repeat(32) };
    Object.assign(vm.videoForm, { title: 'video', categoryId: 1, duration: 2, tags: ['tag'], file: new Blob(['cover']) });
    await vm.upload();
    return vm;
  };
  async function sent(n) {
    for (let i = 0; i < 100 && calls.length < n; i++) await new Promise(resolve => setImmediate(resolve));
    assert.equal(calls.length, n);
    return calls[n - 1];
  }
  return { mount, unmount: vm => component.beforeUnmount.call(vm), sent, calls, counts, errors, dialog, storage, values, component };
}

test('multipart fields appear once, including a full-length description', async () => {
  const f = submissionFixture()
  const vm = await f.mount()
  vm.videoForm.description = 'a'.repeat(4096)
  const pending = vm.submit()
  const call = await f.sent(1)
  assert.deepEqual(call.data.getAll('description'), [vm.videoForm.description])
  assert.equal(new Set(call.data.keys()).size, [...call.data.keys()].length)
  call.finish()
  await pending
})

test('without Web Locks, submission ID changes run inside exclusive IndexedDB transactions', async () => {
  let running = false, count = 0
  const db = {
    close() {},
    transaction(store, access) {
      assert.equal(access, 'readwrite')
      const get = {}, tx = { objectStore: () => ({ get: () => get }) }
      queueMicrotask(() => {
        running = true
        count++
        get.onsuccess()
        running = false
        tx.oncomplete()
      })
      return tx
    },
  }
  const f = submissionFixture(null, { open() {
    const req = { result: db }
    queueMicrotask(() => req.onsuccess())
    return req
  } })
  const a = await f.mount(), b = await f.mount()
  const set = f.storage.setItem
  f.storage.setItem = (...args) => { assert.ok(running); set(...args) }
  const pending = Promise.all([a.submit(), b.submit()])
  await f.sent(2)
  assert.equal(f.calls[0].id, f.calls[1].id)
  f.calls.forEach(call => call.finish())
  await pending
  assert.equal(count, 4)
  assert.equal(f.counts.length, 1)
  const blocked = submissionFixture(null)
  await (await blocked.mount()).submit()
  assert.equal(blocked.calls.length, 0)
})

test('final submit ignores double clicks, keeps the retry key and discards stale responses', async () => {
  const f = submissionFixture();
  const vm = await f.mount();
  const pending = vm.submit();
  await vm.submit();
  const first = await f.sent(1);
  assert.ok(first.id);
  first.fail(new Error('timeout'));
  await pending;
  assert.equal(vm.submitting, false);
  const retry = vm.submit();
  const second = await f.sent(2);
  assert.equal(second.id, first.id);
  second.finish();
  await retry;
  assert.deepEqual(f.counts, ['token-1']);
  const fresh = await f.mount();
  const next = fresh.submit();
  const third = await f.sent(3);
  assert.notEqual(third.id, first.id);
  fresh.user = { userId: '2', token: 'token-2' };
  f.component.watch['user.userId'].call(fresh);
  third.finish();
  await next;
  assert.equal(f.counts.length, 1);
  assert.equal(fresh.submitting, false);
});

test('lost acknowledgement survives remount; simultaneous retries clear only one pending ID and count once', async () => {
  const f = submissionFixture();
  const initial = await f.mount();
  const pending = initial.submit();
  const first = await f.sent(1);
  assert.equal(first.token, 'token-1');
  first.fail(new Error('response lost'));
  await pending;
  f.unmount(initial);
  const a = await f.mount(), b = await f.mount();
  assert.equal(a.submissionId, first.id);
  assert.equal((await f.mount('2')).submissionId, null);
  assert.equal((await f.mount('1', 'b')).submissionId, null);
  const retries = Promise.all([a.submit(), b.submit()]);
  await f.sent(3);
  assert.deepEqual(f.calls.map(c => c.id), [first.id, first.id, first.id]);
  f.calls[2].finish();
  f.calls[1].finish();
  await retries;
  assert.deepEqual(f.counts, ['token-1']);
  assert.equal(f.values.size, 0);
});

test('two tabs opened before the first submit share a key, including after a failed local acknowledgement', async () => {
  const f = submissionFixture();
  const a = await f.mount(), b = await f.mount();
  const both = Promise.all([a.submit(), b.submit()]);
  await f.sent(2);
  assert.equal(f.calls[0].id, f.calls[1].id);
  const remove = f.storage.removeItem;
  f.storage.removeItem = () => { throw new Error('blocked'); };
  f.calls.forEach(call => call.finish());
  await both;
  assert.equal(f.counts.length, 0);
  f.storage.removeItem = remove;
  const retry = await f.mount();
  const pending = retry.submit();
  const call = await f.sent(3);
  assert.equal(call.id, f.calls[0].id);
  call.finish();
  await pending;
  assert.equal(f.counts.length, 1);
  assert.equal(f.values.size, 0);
});

test('a late response cannot clear an explicitly confirmed new post for the same upload', async () => {
  const f = submissionFixture();
  const a = await f.mount();
  const old = a.submit();
  const first = await f.sent(1);
  const b = await f.mount();
  f.dialog.confirm = async () => { throw new Error('cancel'); };
  await b.submitNew();
  assert.equal(f.calls.length, 1);
  f.dialog.confirm = async () => true;
  const next = b.submitNew();
  const second = await f.sent(2);
  assert.notEqual(second.id, first.id);
  first.finish();
  await old;
  assert.equal((await f.mount()).submissionId, second.id);
  second.finish();
  await next;
  assert.equal(f.values.size, 0);
});

test('an unmounted request cannot reset a new form or consume its retry key', async () => {
  const f = submissionFixture();
  const vm = await f.mount();
  const pending = vm.submit();
  const first = await f.sent(1);
  f.unmount(vm);
  first.finish();
  await pending;
  assert.equal((await f.mount()).submissionId, first.id);
  assert.equal(f.counts.length, 0);
});

test('invalid metadata and an unavailable retry store do not dispatch a post', async () => {
  const f = submissionFixture();
  const vm = await f.mount();
  for (const duration of [0, NaN, Infinity, -1]) {
    vm.videoForm.duration = duration;
    await vm.submit();
  }
  vm.videoForm.duration = 1;
  vm.videoForm.tags = ['  '];
  await vm.submit();
  vm.videoForm.tags = ['ok'];
  f.storage.setItem = () => { throw new Error('quota'); };
  await vm.submit();
  assert.equal(f.errors.length, 6);
  assert.equal(f.calls.length, 0);
  assert.equal(vm.submitting, false);
  assert.equal(f.values.size, 0);
});

const file = chunks => ({ name: 'video.MOV', size: chunks * CHUNK_BYTES, slice: (from, to) => ({ from, to }) });
function fixture(overrides = {}) {
  const calls = [], progress = [];
  const api = {
    start: async request => { calls.push(['start', request]); return { uploadId: 'session', status: 'UPLOADING' }; },
    progress: async () => [],
    urls: async (id, offset, limit) => { calls.push(['urls', offset, limit]); return Array.from({ length: limit }, (_, index) => offset + index); },
    put: async part => { calls.push(['put', part]); },
    merge: async id => { calls.push(['merge', id]); return 'media-url'; },
    ...overrides,
  };
  const controller = new AbortController();
  return { calls, progress, api, controller, run: input => uploadVideo(input, 'a'.repeat(32), api, controller.signal, value => progress.push(value)) };
}

test('resumes all uploaded parts and still merges before reporting completion', async () => {
  const f = fixture({ progress: async () => [0, 1] });
  assert.equal(await f.run(file(2)), 'media-url');
  assert.deepEqual(f.calls.map(call => call[0]), ['start', 'merge']);
  assert.deepEqual(f.progress, [95, 100]);
  assert.equal(f.calls[0][1].fileType, 'mov');
});

test('signs bounded windows and only uploads missing parts', async () => {
  const f = fixture({ progress: async () => [0, 32] });
  await f.run(file(34));
  assert.deepEqual(f.calls.filter(call => call[0] === 'urls'), [['urls', 0, 32], ['urls', 32, 2]]);
  assert.equal(f.calls.filter(call => call[0] === 'put').length, 32);
  assert.equal(f.progress.at(-2), 95);
  assert.equal(f.progress.at(-1), 100);
});

test('merge failure preserves incomplete progress and retry can reuse the session', async () => {
  const f = fixture({ progress: async () => [0], merge: async () => { throw new Error('merge failed'); } });
  await assert.rejects(f.run(file(1)), /merge failed/);
  assert.ok(!f.progress.includes(100));
  f.api.merge = async () => 'recovered';
  assert.equal(await f.run(file(1)), 'recovered');
});

test('replacement during a delayed part upload prevents merge and stale progress', async () => {
  let release;
  const f = fixture({ put: () => new Promise(resolve => { release = resolve; }) });
  const pending = f.run(file(1));
  while (!release) await new Promise(resolve => setImmediate(resolve));
  f.controller.abort();
  release();
  await assert.rejects(pending, { name: 'AbortError' });
  assert.ok(!f.calls.some(call => call[0] === 'merge'));
  assert.deepEqual(f.progress, [0]);
});

test('invalid files never create sessions and completed sessions skip storage', async () => {
  const f = fixture();
  await assert.rejects(f.run({ name: 'bad.exe', size: 1 }), /MP4/);
  assert.equal(f.calls.length, 0);
  f.api.start = async () => ({ status: 'COMPLETE', fileUrl: 'existing' });
  assert.equal(await f.run(file(1)), 'existing');
  assert.deepEqual(f.progress, [100]);
});

test('policy POST excludes login credentials and checks storage HTTP status', async () => {
  const original = globalThis.fetch;
  try {
    globalThis.fetch = async (url, options) => {
      assert.equal(url, '/storage');
      assert.equal(options.method, 'POST');
      assert.equal(options.credentials, 'omit');
      assert.equal(options.headers, undefined);
      assert.deepEqual([...options.body.keys()], ['key', 'policy', 'file']);
      return { ok: false };
    };
    await assert.rejects(postUploadPart({ url: '/storage', fields: { key: 'chunk', policy: 'signed' } }, new Blob(['x'])), /分片上传失败/);
  } finally { globalThis.fetch = original; }
});

test('upload page reaches session routes through the application request adapter', async () => {
  const requests = [];
  const source = fs.readFileSync(new URL('../src/api/platform.js', import.meta.url), 'utf8')
    .replace('import request from "@/lib/request"', 'const request = async options => { globalThis.__uploadRequests.push(options); return { data: "ok" }; }')
    .replace('import { postUploadPart } from "@/lib/upload-video.mjs"', 'const postUploadPart = () => {};');
  globalThis.__uploadRequests = requests;
  try {
    const { uploadApi, submitFile } = await import('data:text/javascript;base64,' + Buffer.from(source).toString('base64'));
    await uploadApi.start({ sizeBytes: 1 });
    await uploadApi.progress('session');
    await uploadApi.urls('session', 32, 2);
    await uploadApi.merge('session');
    assert.deepEqual(requests.map(item => item.url), ['/file/uploads', '/file/uploads/session/progress', '/file/uploads/session/urls', '/file/uploads/session/merge']);
    assert.deepEqual(requests[2].params, { offset: 32, limit: 2 });
    const form = new FormData();
    await submitFile(form, 'active-session');
    assert.equal(requests[4].authToken, 'active-session');
    assert.equal(requests[4].url, '/video/submit');
    assert.equal(requests[4].data, form);
  } finally { delete globalThis.__uploadRequests; }
});

test('late categories choose a real ID and do not overwrite the user selection', async () => {
  const f = submissionFixture()
  const vm = await f.mount()
  f.component.watch.categoryList.call(vm, [])
  await vm.submit()
  assert.equal(f.calls.length, 0)
  const categories = [{ categoryId: 7 }, { categoryId: 8 }]
  f.component.watch.categoryList.call(vm, categories)
  const pending = vm.submit()
  const sent = await f.sent(1)
  assert.equal(sent.data.get('categoryId'), '7')
  sent.finish()
  await pending
  vm.videoForm.categoryId = 8
  f.component.watch.categoryList.call(vm, categories)
  assert.equal(vm.videoForm.categoryId, 8)
  vm.categoryList = categories
  vm.init()
  assert.equal(vm.videoForm.categoryId, 7)
})
