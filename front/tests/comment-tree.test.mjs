import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';

function tree(fetchCommentList) {
  const vue = fs.readFileSync(new URL('../src/components/Comment/CommentTree.vue', import.meta.url), 'utf8');
  const script = vue.split('<script>')[1].split('</script>')[0].replace(/^import .*$/gm, '').replace('export default', 'return');
  const noop = () => {};
  const component = new Function('fetchCommentList', 'mapState', 'mapActions', 'useUserStore', 'VAvatar',
    'SubComment', 'FeedbackLikeButton', 'ReplyTextarea', 'ElMessage', 'ElMessageBox', 'fetchDeleteComment', script)(
    fetchCommentList, noop, noop, {}, {}, {}, {}, {}, { error: assert.fail, success: noop },
    { confirm: async () => true }, async () => ({ code: 200 }));
  const vm = { ...component.data(), ...component.methods, $route: { params: { videoId: '10' } },
    $nextTick: noop, isLogin: true, user: { userId: "1", token: "session" }, delOneComment: count => { vm.deleted = count; } };
  return { vm, computed: component.computed };
}

const response = (page, total, items) => ({ code: 200, data: { page, total, items } });

test('a slower page cannot replace the latest page or slice its items twice', async () => {
  const pending = [];
  const { vm, computed } = tree((video, page) => new Promise(resolve => {
    assert.equal(video, '10');
    pending[page] = resolve;
  }));
  const first = vm.getCommentList();
  const second = vm.changePage(2);
  pending[2](response(2, '23', [21, 22, 23]));
  await second;
  pending[1](response(1, 20, []));
  await first;
  assert.equal(vm.page, 2);
  assert.equal(computed.pageCount.call(vm), 2);
  assert.deepEqual(computed.visibleComments.call(vm), [21, 22, 23]);
  vm.isLogin = false;
  assert.deepEqual(computed.visibleComments.call(vm), [21, 22]);
});

test('deleting the last root reloads the clamped page and a new root requests page one', async () => {
  const pages = [];
  const { vm } = tree(async (_, page) => {
    pages.push(page);
    return response(1, 20, [{ commentId: '10', children: [] }]);
  });
  vm.page = 2;
  vm.total = 21;
  vm.commentList = [{ commentId: '1', children: [{ commentId: '2' }] }];
  await vm.deleteComment('1');
  assert.equal(vm.page, 1);
  assert.equal(vm.deleted, 2);
  await vm.addComment({ parentCommentId: '0' });
  vm.addComment({ commentId: '11', parentCommentId: '10' });
  assert.deepEqual(pages, [2, 1]);
  assert.equal(vm.commentList[0].children[0].commentId, '11');
});

test('removing a deep subtree keeps its sibling and avoids recursion', () => {
  const { vm } = tree();
  const children = Array.from({ length: 10000 }, (_, i) => ({ commentId: i + 2, parentCommentId: i + 1 }));
  const sibling = { commentId: 20000, parentCommentId: 1 };
  vm.commentList = [{ commentId: 1, children: [sibling, ...children.reverse()] }];
  vm.delSubComment(children.at(-1));
  assert.equal(vm.deleted, 10000);
  assert.deepEqual(vm.commentList[0].children, [sibling]);
});
