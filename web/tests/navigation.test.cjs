const assert = require('node:assert/strict');
const test = require('node:test');
const { harness } = require('./helpers.cjs');

function swipeFixture(options = {}) {
  const calls = [];
  const { useHorizontalSwipe } = harness({
    globals: { performance, document: { visibilityState: 'visible' } },
    modules: {
      react: { useRef: current => ({ current }) },
      '@capacitor/core': {
        Capacitor: { getPlatform: () => 'android' },
        registerPlugin: () => ({ play: async ({ kind }) => calls.push(kind) }),
      },
    },
  }).load('useHorizontalSwipe.ts');
  const handlers = useHorizontalSwipe({
    onSwipeNext: () => calls.push('next'),
    onSwipePrevious: () => calls.push('previous'),
    ...options,
  });
  const down = {
    isPrimary: true, button: 0, pointerId: 3, clientX: 100, clientY: 10,
    target: { closest: () => null },
  };
  function swipe(x, y = 10, start = down) {
    const end = { ...start, clientX: x, clientY: y };
    handlers.onPointerDown(start);
    handlers.onPointerMove(end);
    handlers.onPointerUp(end);
  }
  function click(detail = 1, nativeEvent = { pointerId: 3 }) {
    let prevented = false;
    let stopped = false;
    handlers.onClickCapture({
      detail, nativeEvent,
      preventDefault: () => { prevented = true; },
      stopPropagation: () => { stopped = true; },
    });
    assert.equal(stopped, prevented);
    return prevented;
  }
  return { handlers, down, calls, swipe, click };
}

test('a swipe consumes only its own trailing click and leaves keyboard activation alone', () => {
  const { calls, swipe, click } = swipeFixture();
  swipe(20);
  assert.deepEqual(calls, ['selection', 'next']);
  assert.equal(click(0), false);
  assert.equal(click(1, { pointerId: 9 }), false);
  assert.equal(click(), true);
  assert.equal(click(), false);
  swipe(175);
  assert.deepEqual(calls, ['selection', 'next', 'selection', 'previous']);
  assert.equal(click(1, {}), true); // Older browsers send MouseEvent without pointerId.
  swipe(20);
  swipe(101); // Some browsers do not synthesize a click after a swipe.
  assert.equal(click(), false);
});

test('blocked directions, vertical scroll, excluded controls and cancellation never commit a swipe', () => {
  const { handlers, down, calls, swipe, click } = swipeFixture({ canSwipeNext: false });
  swipe(20);
  swipe(185, 160);
  swipe(185, 10, { ...down, target: { closest: () => ({}) } });
  handlers.onPointerDown(down);
  handlers.onPointerMove({ ...down, clientX: 180 });
  handlers.onPointerCancel(down);
  handlers.onPointerUp({ ...down, clientX: 180 });
  assert.deepEqual(calls, []);
  assert.equal(click(), false);
});

test('an outgoing panel takes the new direction and no longer receives interaction', () => {
  let present = true;
  let reduced = false;
  const { SlidingPanel } = harness({ modules: {
    'motion/react': { motion: { div: 'div' }, useIsPresent: () => present, useReducedMotion: () => reduced },
  } }).load('motion.ts');
  assert.equal(SlidingPanel({ direction: 1 }).props.inert, false);
  present = false;
  for (const kind of ['segment', 'step', 'week']) {
    const panel = SlidingPanel({ direction: 1, kind }).props;
    assert.equal(panel.inert, true);
    assert.ok(panel.variants[panel.exit](-1).x > 0);
    assert.ok(panel.variants[panel.exit](1).x < 0);
  }
  reduced = true;
  const panel = SlidingPanel({ direction: 1 }).props;
  assert.equal(panel.initial, false);
  assert.equal(panel.exit.transition.duration, 0);
});

function preloadFixture({ connection = {}, idle = true } = {}) {
  const jobs = new Map();
  let id = 0;
  const schedule = job => { jobs.set(++id, job); return id; };
  const cancel = key => jobs.delete(key);
  const window = idle
    ? { requestIdleCallback: schedule, cancelIdleCallback: cancel }
    : { setTimeout: schedule, clearTimeout: cancel };
  const { preloadTabs } = harness({
    globals: { window, document: { hidden: false }, navigator: { connection, onLine: true } },
  }).load('preload.ts');
  function run() {
    assert.equal(jobs.size, 1);
    const [[key, job]] = jobs;
    jobs.delete(key);
    return job();
  }
  return { preloadTabs, jobs, run };
}

test('one tab loads per idle period, even across slow and rejected requests', async () => {
  const { preloadTabs, jobs, run } = preloadFixture();
  let release;
  const calls = [];
  preloadTabs([
    () => new Promise(resolve => { calls.push('first'); release = resolve; }),
    async () => { calls.push('second'); throw new Error('offline'); },
    async () => calls.push('third'),
  ]);
  assert.deepEqual(calls, []);
  const first = run();
  assert.equal(jobs.size, 0);
  release();
  await first;
  assert.deepEqual(calls, ['first']);
  await run();
  await run();
  assert.deepEqual(calls, ['first', 'second', 'third']);
  assert.equal(jobs.size, 0);
});

test('save-data and slow networks block background imports, including changes while queued', async () => {
  let calls = 0;
  const load = async () => { calls++; };
  for (const connection of [{ saveData: true }, { effectiveType: '2g' }, { effectiveType: 'slow-2g' }]) {
    const { preloadTabs, jobs } = preloadFixture({ connection });
    preloadTabs([load]);
    assert.equal(jobs.size, 0);
  }
  const connection = {};
  const { preloadTabs, run } = preloadFixture({ connection });
  preloadTabs([load]);
  connection.saveData = true;
  await run();
  assert.equal(calls, 0);
});

test('unmount cancels pending work and does not restart after an in-flight import', async () => {
  for (const idle of [false, true]) {
    const { preloadTabs, jobs, run } = preloadFixture({ idle });
    const load = async () => {};
    preloadTabs([load])();
    assert.equal(jobs.size, 0);
    const stop = preloadTabs([load, load]);
    const inFlight = run();
    stop();
    await inFlight;
    assert.equal(jobs.size, 0);
  }
});
