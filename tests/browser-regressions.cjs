const assert = require('node:assert/strict');
const { createHmac, randomUUID, webcrypto } = require('node:crypto');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const source = (name) => readFileSync(path.join(__dirname, '..', 'browser-extension', name), 'utf8');
const key = '17'.repeat(32);
const extensionUrl = 'chrome-extension://abcdefghijklmnopabcdefghijklmnop/';

function worker() {
  const outgoing = [];
  const forwards = [];
  const live = new Map();
  const quizFrames = new Set();
  const listeners = {};
  let clock = 10000;
  let socket;
  let activeTab = { id: 2 };
  class MockWebSocket {
    static OPEN = 1;
    readyState = 1;
    constructor() { socket = this; }
    async receive(message) { await this.onmessage({ data: JSON.stringify(message) }); }
    send(message) { outgoing.push(JSON.parse(message)); }
    close() { this.onclose({ code: 1000 }); }
  }

  const chrome = {
    storage: { local: { get: async () => ({ pairingKey: key }), set: async () => {}, remove: async () => {} },
      session: { get: async () => ({}), set: async () => {}, remove: async () => {} } },
    alarms: { create() {}, onAlarm: { addListener() {} } },
    action: { setBadgeText() {}, setBadgeBackgroundColor() {} },
    runtime: { getURL: (file) => extensionUrl + file, onMessage: { addListener: (fn) => { listeners.runtime = fn; } } },
    webNavigation: { getAllFrames: async ({ tabId }) => live.get(tabId),
      onCommitted: { addListener: (fn) => { listeners.committed = fn; } } },
    tabs: { get: async (id) => ({ id }), query: async () => [activeTab], onRemoved: { addListener() {} },
      sendMessage: async (tabId, msg, options) => {
        forwards.push({ tabId, msg, options });
        return msg.type === 'CHECK_QUIZ' ? quizFrames.has(options.documentId) : { ok: true };
      } }
  };
  class Clock extends Date { static now() { return clock; } }
  const context = vm.createContext({ chrome, WebSocket: MockWebSocket, Date: Clock, URL, TextEncoder,
    crypto: webcrypto, setTimeout: () => 0, clearTimeout() {} });
  vm.runInContext(source('background.js'), context);

  const pos = (tabId, frameId, label, active = true) => ({
    tab: { id: tabId, url: 'https://course.test/' + tabId, active },
    frameId, documentId: label, documentLifecycle: 'active'
  });
  const runtime = (message, sender) => new Promise((resolve) => listeners.runtime(message, sender, resolve));
  const report = (sender, fields = {}) => runtime({ type: 'FRAME_STATUS', payload: {
    url: sender.frameId === 0 ? sender.tab.url : 'https://course.test/frame/' + sender.documentId,
    ...fields
  } }, sender);
  const result = () => outgoing.filter(({ type }) => type === 'ACTION_RESULT').at(-1);
  const status = () => outgoing.filter(({ type }) => type === 'STATUS_REPORT').at(-1)?.payload;
  const popup = (type) => runtime({ type }, { url: extensionUrl + 'popup.html' });

  async function pair(proofCorrect = true) {
    await vm.runInContext('ready', context);
    const nonce = '03'.repeat(32);
    await socket.receive({ type: 'AUTH_CHALLENGE', payload: { nonce } });
    const response = outgoing.at(-1);
    assert.equal(response.type, 'AUTH_RESPONSE');
    assert.match(response.payload.nonce, /^[0-9a-f]{64}$/);
    const proof = (role) => createHmac('sha256', Buffer.from(key, 'hex'))
      .update([role, nonce, response.payload.nonce].join(':')).digest('hex');
    assert.equal(response.payload.proof, proof('extension'));
    await socket.receive({ type: 'AUTH_OK', payload: { proof: proofCorrect ? proof('desktop') : 'fe'.repeat(32) } });
  }

  return { chrome, live, quizFrames, pos, report, runtime, result, status, pair, forwards, popup,
    setActiveTab: (tab) => { activeTab = tab; },
    advance: (ms) => { clock += ms; },
    command: (target, requestId, type = 'SWITCH_NEXT') => socket.receive({ type, payload: target, requestId }),
    commit: (tabId, frameId, documentId, url) =>
      listeners.committed({ tabId, frameId, documentId, url, documentLifecycle: 'active' })
  };
}

test('extension withholds status unless the desktop proves possession of the pairing key', async () => {
  const bridge = worker();
  await bridge.pair(false);
  await bridge.report(bridge.pos(1, 0, 'page-a'), { videoFound: true });
  assert.equal(bridge.status(), undefined);
});

test('video and quiz frames merge independently, and empty, navigated and expired frames clear', async () => {
  const bridge = worker();
  await bridge.pair();
  const top = bridge.pos(1, 0, 'page-a');
  const video = bridge.pos(1, 1, 'video-a');
  const quiz = bridge.pos(1, 2, 'quiz-a');
  await bridge.report(top);
  await bridge.report(video, { videoFound: true, currentTime: 71 });
  await bridge.report(quiz, { quizDetected: true });
  assert.equal(bridge.status().quizDetected, true);
  assert.equal(bridge.status().currentTime, 71);

  await bridge.report(quiz);
  assert.equal(bridge.status().quizDetected, false);
  await bridge.report(quiz, { quizDetected: true });
  bridge.commit(1, 2, 'quiz-b');
  assert.equal(bridge.status().quizDetected, false);
  await bridge.report(quiz, { quizDetected: true });
  assert.equal(bridge.status().quizDetected, false);
  await bridge.report(bridge.pos(1, 2, 'quiz-b'), { quizDetected: true });
  assert.equal(bridge.status().quizDetected, true);

  bridge.advance(8100);
  await bridge.report(top);
  assert.equal(bridge.status().videoFound, false);
  assert.equal(bridge.status().quizDetected, false);
  await bridge.report(video, { videoFound: true });
  await bridge.runtime({ type: 'FRAME_GONE' }, video);
  assert.equal(bridge.status().videoFound, false);
});

test('switch stays with the source tab and document, checks subframe quizzes, and rejects stale documents', async () => {
  const bridge = worker();
  await bridge.pair();
  const a = bridge.pos(1, 0, 'page-a');
  const b = bridge.pos(2, 0, 'page-b');
  const frame = bridge.pos(1, 4, 'video-a');
  const videoUrl = 'https://course.test/frame/video-a';
  bridge.live.set(1, [
    { frameId: 0, documentId: a.documentId, url: a.tab.url },
    { frameId: 4, documentId: frame.documentId, url: videoUrl }
  ]);
  await bridge.report(a);
  await bridge.report(frame, { videoFound: true, ended: true, videoId: 'video-1' });
  await bridge.report(b, { videoFound: true, ended: false });
  assert.equal(bridge.status().tabId, 1);
  const target = { ...bridge.status(), automatic: true };
  await bridge.command(target, 'switch-1');
  const forward = bridge.forwards.find(({ msg }) => msg.type === 'SWITCH_NEXT');
  assert.equal(forward.tabId, 1);
  assert.equal(forward.options.documentId, a.documentId);
  assert.equal(bridge.result().requestId, 'switch-1');
  assert.equal(bridge.result().payload.ok, true);

  bridge.quizFrames.add(frame.documentId);
  await bridge.command(target, 'switch-2');
  assert.equal(bridge.result().payload.ok, false);
  assert.equal(bridge.result().payload.retryable, true);
  bridge.live.set(1, [{ frameId: 0, documentId: 'another-document', url: a.tab.url }]);
  await bridge.command(target, 'switch-3');
  assert.equal(bridge.result().payload.ok, false);
  assert.equal(bridge.result().payload.retryable, false);
  assert.equal(bridge.forwards.filter(({ msg }) => msg.type === 'SWITCH_NEXT').length, 1);
});

test('content script retries failed lookups and deduplicates a click if its reply was lost', () => {
  const location = { href: 'https://course.test/a', hostname: 'course.test' };
  const window = { getComputedStyle: () => ({ opacity: '1' }), addEventListener() {} };
  window.top = window;
  const rect = () => ({ width: 120, height: 80 });
  const video = { ended: false, paused: true, currentTime: 59, duration: 60, currentSrc: 'video.mp4',
    getBoundingClientRect: rect };
  let clicks = 0;
  let buttonAvailable = false;
  const button = { innerText: '下一节', getBoundingClientRect: rect, closest: () => null, click: () => { clicks++; } };
  const document = { title: '测试课程',
    querySelectorAll: (selector) => selector === 'video' ? [video]
      : selector.startsWith('button, a,') && buttonAvailable ? [button] : [] };
  let listener;
  let tick;
  let lastStatus;
  const chrome = { runtime: { onMessage: { addListener: (fn) => { listener = fn; } },
    sendMessage: (msg) => { if (msg.type === 'FRAME_STATUS') lastStatus = msg.payload; } } };
  class MutationObserver {}
  const context = vm.createContext({ window, location, document, chrome, MutationObserver,
    crypto: { randomUUID }, setInterval: (fn) => { tick = fn; } });
  vm.runInContext(source('content.js'), context);
  tick();
  const target = { url: location.href, videoUrl: location.href, videoFrameId: 0, automatic: true,
    videoId: lastStatus.videoId, currentCatalogIndex: -1 };
  const run = (requestId) => {
    let result;
    listener({ type: 'SWITCH_NEXT', payload: target, requestId }, {}, (value) => { result = value; });
    return result;
  };

  assert.equal(run('switch-1').ok, false);
  video.ended = true;
  assert.equal(run('switch-1').retryable, true);
  buttonAvailable = true;
  assert.equal(run('switch-1').ok, true);
  assert.equal(run('switch-1').ok, true);
  assert.equal(run('new-connection-request').ok, true);
  assert.equal(clicks, 1);
});

test('only a manually bound same-origin tab can send a quiz or receive an answer', async () => {
  const bridge = worker();
  await bridge.pair();
  const top = bridge.pos(1, 0, 'course');
  const quiz = bridge.pos(1, 2, 'quiz-frame');
  bridge.live.set(1, [
    { frameId: 0, documentId: top.documentId, url: top.tab.url, documentLifecycle: 'active' },
    { frameId: 2, documentId: quiz.documentId, documentLifecycle: 'active' }
  ]);
  await bridge.report(top, { videoFound: true });
  const question = { id: 'question-one', question: '2 + 2 ?', multiple: false, options: ['3', '4'] };
  await bridge.report(quiz, { quizDetected: true, quizQuestion: question });
  assert.equal(bridge.status().quizDetected, true);
  assert.equal(bridge.status().quizQuestion, undefined);
  const unauthorized = { tabId: 1, documentId: top.documentId, url: top.tab.url,
    quizDocumentId: quiz.documentId, quizBindingId: 'wrong', quizId: question.id, choices: [2] };
  await bridge.command(unauthorized, 'unbound', 'ANSWER_QUIZ');
  assert.equal(bridge.result().payload.ok, false);
  assert.equal(bridge.forwards.length, 0);

  bridge.setActiveTab(top.tab);
  await bridge.popup('POPUP_PIN_CURRENT_TAB');
  const { tabId, documentId, url, quizDocumentId, quizBindingId } = bridge.status();
  const target = { tabId, documentId, url, quizDocumentId, quizBindingId, quizId: question.id, choices: [2] };
  assert.equal(bridge.status().quizQuestion.id, question.id);
  await bridge.command(target, 'answer-1', 'ANSWER_QUIZ');
  assert.equal(bridge.forwards.at(-1).options.documentId, quiz.documentId);
  assert.equal(bridge.result().payload.ok, true);
  assert.equal(await bridge.runtime({ type: 'CHECK_QUIZ_SUBMISSION', target }, quiz), true);

  await bridge.report(quiz, { quizDetected: true, quizQuestion: { ...question, id: 'question-two' } });
  await bridge.command(target, 'answer-2', 'ANSWER_QUIZ');
  assert.equal(bridge.result().payload.ok, false);

  await bridge.popup('POPUP_UNPIN_TAB');
  assert.equal(await bridge.runtime({ type: 'CHECK_QUIZ_SUBMISSION', target }, quiz), false);
  await bridge.popup('POPUP_PIN_CURRENT_TAB');
  assert.equal(await bridge.runtime({ type: 'CHECK_QUIZ_SUBMISSION', target }, quiz), false);
  const rebound = { ...target, quizBindingId: bridge.status().quizBindingId, quizId: 'question-two' };
  assert.equal(await bridge.runtime({ type: 'CHECK_QUIZ_SUBMISSION', target: rebound }, quiz), true);

  const externalUrl = 'https://different.test/not-a-course';
  bridge.live.set(1, [{ frameId: 0, documentId: 'external', url: externalUrl, documentLifecycle: 'active' }]);
  await bridge.commit(1, 0, 'external', externalUrl);
  await bridge.report({ ...top, documentId: 'external', tab: { ...top.tab, url: externalUrl } },
    { quizDetected: true, quizQuestion: question });
  assert.equal(bridge.status().quizQuestion, undefined);
  assert.equal(await bridge.runtime({ type: 'CHECK_QUIZ_SUBMISSION', target: rebound }, quiz), false);
  const returned = bridge.pos(1, 0, 'returned-course');
  await bridge.commit(1, 0, returned.documentId, returned.tab.url);
  await bridge.report(returned, { quizDetected: true, quizQuestion: question });
  assert.equal(bridge.status().quizQuestion, undefined);
  assert.equal(bridge.forwards.filter(({ msg }) => msg.type === 'ANSWER_QUIZ').length, 1);
});

test('locate sends play only to the selected live iframe document', async () => {
  const bridge = worker();
  await bridge.pair();
  const top = bridge.pos(1, 0, 'top');
  const frame = { parentDocumentId: top.documentId, url: 'https://player.test/', documentLifecycle: 'active' };
  bridge.live.set(1, [
    { ...frame, frameId: 1, documentId: 'selected' },
    { ...frame, frameId: 2, documentId: 'sibling' },
    { ...frame, frameId: 3, documentId: 'nested', parentDocumentId: 'sibling' }
  ]);
  assert.equal((await bridge.runtime({ type: 'IFRAME_PLAYER_SCROLLED', documentId: 'selected' }, top)).ok, true);
  assert.equal((await bridge.runtime({ type: 'IFRAME_PLAYER_SCROLLED', documentId: 'nested' }, top)).ok, false);
  assert.equal((await bridge.runtime({ type: 'IFRAME_PLAYER_SCROLLED', documentId: 'gone' }, top)).ok, false);
  assert.deepEqual(bridge.forwards.map(({ options }) => options.documentId), ['selected']);
});

test('quiz ignores an invisible control but keeps a hidden native input with a visible label', () => {
  const window = { getComputedStyle: () => ({}), addEventListener() {} };
  window.top = window;
  const context = vm.createContext({ window, location: { href: 'https://course.test', hostname: 'course.test' },
    document: {}, crypto: { randomUUID }, setInterval() {}, MutationObserver: class {},
    chrome: { runtime: { sendMessage() {}, onMessage: { addListener() {} } } } });
  vm.runInContext(source('content.js').replace(/\}\)\(\);\s*$/, 'globalThis.inspectQuiz = readQuiz; })();'), context);
  const rect = () => ({ width: 40, height: 20 });
  const heading = { getAttribute: () => null, innerText: 'Pick one', getBoundingClientRect: rect };
  const controls = [];
  const modal = { innerText: 'Pick one', closest: () => null, contains: () => true,
    querySelectorAll(selector) {
      if (selector.startsWith('input:not')) return [];
      if (selector.startsWith('[data-question]')) return [heading];
      return controls;
    } };
  const option = (text, visible, labels = []) => ({ tagName: 'INPUT', type: 'radio', name: 'answer',
    checked: false, labels, parentElement: modal, closest: () => null,
    getAttribute: (name) => name === 'aria-label' ? text : null,
    getBoundingClientRect: () => visible ? rect() : { width: 0, height: 0 } });
  controls.push(option('A', true), option('ignored', false),
    option(null, false, [{ innerText: 'B', getBoundingClientRect: rect }]));
  assert.deepEqual(Array.from(context.inspectQuiz(modal).options, (choice) => choice.text), ['A', 'B']);
});

function videoEntryPage(labels, savedSelector, study = false) {
  const events = [];
  let visible = false, receive, finish;
  const result = new Promise((resolve) => { finish = resolve; });
  const rect = () => ({ width: 400, height: 220 });
  const window = { getComputedStyle: () => ({}), addEventListener() {}, scrollBy() {}, scrollY: 0, innerHeight: 800 };
  window.top = window;
  const video = { tagName: 'VIDEO', paused: true, ended: false, duration: 30, parentElement: null,
    getBoundingClientRect: () => visible ? rect() : { width: 0, height: 0 }, scrollIntoView() {},
    async play() { this.paused = false; events.push('play'); } };
  const controls = labels.map((label) => ({ innerText: label, getAttribute: () => null,
    getBoundingClientRect: rect, closest: () => null, matches: () => false,
    click() { events.push(label); queueMicrotask(() => { visible = true; }); } }));
  let scans = 0;
  const document = { title: '课程', getElementById: () => null,
    querySelector(selector) {
      return selector.includes('.prev_ul') && ++scans > 2 ? controls[0] : null;
    },
    querySelectorAll(selector) {
      if (selector === 'video') return [video];
      if (study && selector === '#mainid .prev_ul > li[role="option"][id^="dct"]') return scans > 2 ? controls : [];
      if (!study && selector.startsWith('button, a[href]')) return controls;
      if (savedSelector && selector === savedSelector) return [controls[0]];
      return [];
    } };
  const chrome = { runtime: { onMessage: { addListener: (fn) => { receive = fn; } },
    sendMessage(msg, callback) {
      if (msg.type === 'GET_RULES') callback({ rulesByHost: { 'course.test': { videoEntrySelector: savedSelector } } });
      if (msg.type === 'VIDEO_ENTRY_OPENING') return Promise.resolve({ ok: true });
      if (msg.type === 'ACTION_RESULT') finish(msg.payload);
    }
  } };
  const location = new URL(study ? 'https://mooc1.chaoxing.com/mycourse/studentstudy' : 'https://course.test/study');
  const context = vm.createContext({ window, location, URL, document, chrome, crypto: { randomUUID },
    setInterval() {}, setTimeout: (fn) => queueMicrotask(fn), MutationObserver: class {} });
  vm.runInContext(source('content.js'), context);
  return { events, controls, document, window,
    step(step) {
      let result;
      receive({ type: 'FLOW_STEP', payload: { step, url: location.href } }, {}, value => { result = value; });
      return result;
    },
    async locate(payload) { receive({ type: 'LOCATE_AND_PLAY', payload }, {}, () => {}); return result; } };
}

test('custom steps check viewport position, exact text and uniqueness before clicking', () => {
  const page = videoEntryPage(['2视频', '提交']);
  page.window.innerWidth = 1000;
  page.document.elementFromPoint = (x,y) => {
    assert.deepEqual([x,y], [250,400]);
    return { closest: () => page.controls[0] };
  };
  for (const el of page.controls) {
    el.matches = selector => selector.startsWith('button,');
    el.scrollIntoView = () => {};
  }
  const point = { kind: 'point', target: '25,50', label: '2 视频' };
  assert.equal(page.step(point).ok, true);
  assert.equal(page.step({ ...point, label: '播放' }).ok, false);
  const click = { kind: 'click', target: 'button, a[href]', label: '2视频' };
  assert.equal(page.step(click).ok, true);
  assert.equal(page.step({ ...click, label: '提交' }).ok, false);
  page.controls[1].innerText = '2视频';
  assert.equal(page.step(click).ok, false);
  assert.deepEqual(page.events, ['2视频', '2视频']);
});

test('page flow runs in order on the bound document only and stops when unbound', async () => {
  const bridge = worker();
  await bridge.pair();
  const top = bridge.pos(1, 0, 'top');
  bridge.live.set(1, [{ ...top, url: top.tab.url }]);
  bridge.setActiveTab(top.tab);
  await bridge.popup('POPUP_PIN_CURRENT_TAB');
  await bridge.report(top);
  const flow = { page: top.tab.url, play: true, steps: [
    { kind: 'scroll', target: '300' }, { kind: 'click', target: '#dct2', label: '2视频' }
  ] };
  const target = { ...bridge.status(), operation: 'run', flow };
  const run = (changes) => bridge.command({ ...target, ...changes }, 'run', 'PAGE_FLOW');
  await run({ quizBindingId: 'bad' });
  await run({ documentId: 'old' });
  await run({ flow: { ...flow, page: 'https://course.test/other' } });
  assert.equal(bridge.forwards.length, 0);
  await run();
  assert.equal(bridge.result().payload.ok, true);
  assert.deepEqual(bridge.forwards.map(f => f.msg.payload.step?.kind || f.msg.type), ['scroll', 'click', 'LOCATE_AND_PLAY']);
  assert.ok(bridge.forwards.every(f => f.options.documentId === 'top'));
  const send = bridge.chrome.tabs.sendMessage;
  bridge.chrome.tabs.sendMessage = async (...args) => {
    await bridge.popup('POPUP_UNPIN_TAB');
    return send(...args);
  };
  await run();
  assert.equal(bridge.result().payload.ok, false);
  assert.equal(bridge.forwards.length, 4);
});

test('Chaoxing waits for chapter options and selects video by label, independent of position', async () => {
  for (const labels of [['1PPT', '2视频'], ['1 PPT', '2章节测试', '3 视频']]) {
    const course = videoEntryPage(labels, null, true);
    assert.equal((await course.locate({ allowVideoEntry: true })).ok, true);
    assert.deepEqual(course.events, [labels.at(-1), 'play']);
  }
});

test('Chaoxing skips active, ambiguous and unrelated options', async () => {
  for (const labels of [['1PPT', '2视频'], ['1视频', '2视频'], ['1PPT', '2视频测试']]) {
    const course = videoEntryPage(labels, null, true);
    if (labels.join() === '1PPT,2视频') course.controls[1].matches = sel => sel.includes('.active');
    assert.equal((await course.locate({ allowVideoEntry: true })).ok, false);
    assert.deepEqual(course.events, []);
  }
});

test('Chaoxing cards can only forward to their own active video frame', async () => {
  const bridge = worker();
  await bridge.pair();
  const cards = bridge.pos(1, 1, 'cards');
  const base = 'https://mooc1.chaoxing.com';
  cards.tab.url = base + '/mycourse/studentstudy';
  const video = { documentId: 'video', parentDocumentId: 'cards', documentLifecycle: 'active',
    url: base + '/ananas/modules/video/index.html' };
  bridge.live.set(1, [{ documentId: 'cards', parentFrameId: 0, documentLifecycle: 'active',
    url: base + '/mooc-ans/knowledge/cards?num=1' }, video]);
  const send = () => bridge.runtime({ type: 'IFRAME_PLAYER_SCROLLED', documentId: 'video' }, cards);
  assert.equal((await send()).ok, true);
  video.parentDocumentId = 'other';
  assert.equal((await send()).ok, false);
  video.parentDocumentId = 'cards';
  video.url = base + '/ananas/modules/pdf/index.html';
  assert.equal((await send()).ok, false);
  assert.deepEqual(bridge.forwards.map(({ options }) => options.documentId), ['video']);
});

test('locate opens the unique video tab and waits for a formerly hidden player', async () => {
  const course = videoEntryPage(['资料下载', '课程视频']);
  assert.equal((await course.locate({ allowVideoEntry: true })).ok, true);
  assert.deepEqual(course.events, ['课程视频', 'play']);
});

test('locate ignores ambiguous or unauthorized heuristics and honors a saved entrance', async () => {
  const ambiguous = videoEntryPage(['课程视频', '视频学习']);
  assert.equal((await ambiguous.locate({ allowVideoEntry: true })).ok, false);
  assert.deepEqual(ambiguous.events, []);
  const unbound = videoEntryPage(['课程视频']);
  assert.equal((await unbound.locate({})).ok, false);
  assert.deepEqual(unbound.events, []);
  const recorded = videoEntryPage(['录播区', '课程视频'], '#recorded');
  assert.equal((await recorded.locate({})).ok, true);
  assert.deepEqual(recorded.events, ['录播区', 'play']);
});

test('video entrance resumes in its same-origin destination document only once', async () => {
  const bridge = worker();
  await bridge.pair();
  const old = bridge.pos(1, 0, 'before');
  await bridge.report(old);
  const rejected = await bridge.runtime({ type: 'VIDEO_ENTRY_OPENING', userInitiated: true,
    destination: 'https://elsewhere.test/video' }, old);
  assert.equal(rejected.ok, false);
  const destination = old.tab.url + '/video';
  assert.equal((await bridge.runtime({ type: 'VIDEO_ENTRY_OPENING', userInitiated: true, destination }, old)).ok, true);
  const next = { ...old, documentId: 'after', tab: { ...old.tab, url: destination } };
  await bridge.commit(1, 0, next.documentId, destination);
  await bridge.report(next);
  await bridge.report(next);
  assert.equal(bridge.forwards.length, 1);
  assert.equal(bridge.forwards[0].options.documentId, 'after');
  assert.equal(bridge.forwards[0].msg.payload.entryAlreadyOpened, true);
});

test('binding a browser settings page preserves the previous course', async () => {
  const bridge = worker();
  await bridge.pair();
  bridge.setActiveTab({ id: 12, url: 'https://course.test/lesson' });
  assert.equal((await bridge.popup('POPUP_PIN_CURRENT_TAB')).ok, true);
  bridge.setActiveTab({ id: 13, url: 'chrome://extensions/' });
  assert.equal((await bridge.popup('POPUP_PIN_CURRENT_TAB')).ok, false);
  assert.equal((await bridge.popup('POPUP_GET_STATE')).manuallyPinnedTabId, 12);
});
