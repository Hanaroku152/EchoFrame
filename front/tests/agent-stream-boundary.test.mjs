import test from 'node:test';
import assert from 'node:assert/strict';
import { createRunMonitor } from '../src/agent/run-monitor.mjs';

const marker = '本周差评率 97% E6_PRIVATE_83c2';
const exposed = turn => JSON.stringify([turn.streamingText, turn.streamingNotes]).includes(marker);
function send(receive, sequence, type, text = marker) {
  receive({ type, payload: { sequence, data: { text } } });
}
const applySnapshot = (turn, snapshot) => { turn.snapshot = snapshot; };

test('a closed segment or terminal event cannot be reopened by a late delta', async () => {
  const turn = { runId: 'active', events: [], streamTiming: { submitted: performance.now() } };
  const visible = [];
  const monitor = createRunMonitor({
    notice: { value: '' }, applySnapshot,
    getAgentRun: async () => ({ status: 'SUCCEEDED', answer: { text: 'approved' } }),
    readAgentEvents: async (_, cursor, signal, receive) => {
      send(receive, 1, 'TEXT_START');
      send(receive, 2, 'TEXT_DELTA');
      send(receive, 3, 'TEXT_END');
      send(receive, 4, 'TEXT_DELTA');
      visible.push(turn.streamingText);
      send(receive, 5, 'TEXT_START');
      send(receive, 6, 'TEXT_DELTA', 'approved');
      visible.push(turn.streamingText);
      send(receive, 7, 'ANSWER', 'approved');
      send(receive, 8, 'TEXT_START');
      send(receive, 9, 'TEXT_DELTA');
      visible.push(turn.streamingText);
    },
  });
  try {
    await monitor.start(turn);
    assert.deepEqual(visible, ['', 'approved', '']);
    assert.ok(turn.streamTiming.finalReadableMs >= 0);
    assert.equal(turn.snapshot.answer.text, 'approved');
  } finally { monitor.stop(); }
});

test('no candidate after the end of a segment, terminal snapshot or delayed SSE', async () => {
  const results = [];
  for (const status of ['FAILED', 'CANCELLED', 'NEEDS_INPUT', 'SUCCEEDED']) {
    const turn = { runId: 'run', events: [] };
    let late, intermediate, current;
    const snapshot = status === 'SUCCEEDED' ? { status, answer: { text: 'verified' } } : { status };
    const monitor = createRunMonitor({
      notice: { value: '' }, applySnapshot, getAgentRun: async () => snapshot,
      readAgentEvents: async (_, cursor, signal, receive) => {
        late = receive;
        send(receive, 1, 'TEXT_START');
        send(receive, 2, 'TEXT_DELTA');
        send(receive, 3, 'TEXT_END');
        intermediate = exposed(turn);
        send(receive, 4, 'TEXT_START');
        send(receive, 5, 'TEXT_DELTA');
        send(receive, 5, 'TEXT_DELTA');
        current = turn.streamingText;
      },
    });
    try {
      await monitor.start(turn);
      assert.equal(current, marker);
      const retained = exposed(turn);
      send(late, 6, 'TEXT_DELTA');
      results.push([status, intermediate, retained, exposed(turn)]);
      assert.deepEqual(turn.snapshot, snapshot);
    } finally { monitor.stop(); }
  }
  console.log('E6,terminal,' + JSON.stringify(results));
  assert.ok(results.every(row => !row.slice(1).some(Boolean)));
});

test('poll wins before SSE closes and switching turns clears transient text', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const old = { runId: 'old', events: [] };
  const next = { runId: 'next', events: [] };
  let late;
  const monitor = createRunMonitor({
    notice: { value: '' }, applySnapshot,
    getAgentRun: async () => ({ status: 'CANCELLED' }),
    readAgentEvents: (id, cursor, signal, receive) => new Promise(resolve => {
      late = receive;
      send(receive, 1, 'TEXT_START');
      send(receive, 2, 'TEXT_DELTA');
      signal.addEventListener('abort', resolve, { once: true });
    }),
  });
  try {
    const first = monitor.start(old);
    const second = monitor.start(next);
    await first;
    t.mock.timers.tick(2500);
    await second;
    send(late, 3, 'TEXT_DELTA');
    console.log('E6,switch,poll,' + exposed(old) + ',' + exposed(next));
    assert.equal(next.snapshot.status, 'CANCELLED');
    assert.ok(!exposed(old) && !exposed(next));
  } finally { monitor.stop(); }
});

test('terminal history never reopens provisional text during replay', async () => {
  const turn = { runId: 'closed', events: [], snapshot: { status: 'SUCCEEDED', answer: { text: 'verified' } } };
  let flashed = false;
  const monitor = createRunMonitor({
    notice: { value: '' }, applySnapshot, getAgentRun: async () => turn.snapshot,
    readAgentEvents: async (_, cursor, signal, receive) => {
      send(receive, 1, 'TEXT_START');
      send(receive, 2, 'TEXT_DELTA');
      send(receive, 3, 'TEXT_END');
      flashed = exposed(turn);
    },
  });
  try {
    await monitor.start(turn);
    console.log('E6,history,' + flashed);
    assert.equal(flashed, false);
    assert.equal(turn.snapshot.answer.text, 'verified');
  } finally { monitor.stop(); }
});
