const DEFAULT_WS_PORT = 18765;
const KEEPALIVE_ALARM = 'course-helper-keepalive';
const FRAME_TTL_MS = 8000;
const HEX_256 = /^[0-9a-f]{64}$/;

let ws = null;
let wsPort = DEFAULT_WS_PORT;
let pairingKey = '';
let connected = false;
let pairingFailed = false;
let reconnectTimer = null;
let rulesByHost = {};
let monitoredTabId = null;
let manuallyPinnedTabId = null;
let quizBinding = null;
const tabFrameStates = new Map();
const pendingSwitches = new Set();

async function init() {
  const [stored, session] = await Promise.all([
    chrome.storage.local.get(['wsPort', 'pairingKey', 'rulesByHost', 'manuallyPinnedTabId']),
    chrome.storage.session.get('quizBinding')
  ]);
  wsPort = stored.wsPort || DEFAULT_WS_PORT;
  pairingKey = stored.pairingKey || '';
  rulesByHost = stored.rulesByHost || {};
  manuallyPinnedTabId = stored.manuallyPinnedTabId ?? null;
  quizBinding = session.quizBinding ?? null;
  chrome.alarms.create(KEEPALIVE_ALARM, { periodInMinutes: 0.5 });
  connectWebSocket();
}

async function sign(key, role, serverNonce, clientNonce) {
  return hex(await crypto.subtle.sign('HMAC', key,
    new TextEncoder().encode([role, serverNonce, clientNonce].join(':'))));
}

function hex(buffer) {
  return Array.from(new Uint8Array(buffer), (byte) => byte.toString(16).padStart(2, '0')).join('');
}

function connectWebSocket() {
  if (!HEX_256.test(pairingKey) || ws) return;
  const socket = new WebSocket('ws://127.0.0.1:' + wsPort);
  ws = socket;
  const secret = pairingKey;
  let expectedProof;
  let challenged = false;
  let invalidServerProof = false;
  const authTimeout = setTimeout(() => socket.close(), 10000);

  socket.onmessage = async (event) => {
    if (ws !== socket) return;
    try {
      const msg = JSON.parse(event.data);
      if (connected) {
        await handleDesktopCommand(msg, socket);
        return;
      }
      if (!challenged && msg.type === 'AUTH_CHALLENGE' && HEX_256.test(msg.payload?.nonce)) {
        challenged = true;
        const serverNonce = msg.payload.nonce;
        const clientNonce = hex(crypto.getRandomValues(new Uint8Array(32)));
        const key = await crypto.subtle.importKey('raw',
          Uint8Array.from(secret.match(/../g), (byte) => parseInt(byte, 16)),
          { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
        expectedProof = await sign(key, 'desktop', serverNonce, clientNonce);
        const proof = await sign(key, 'extension', serverNonce, clientNonce);
        if (ws === socket && socket.readyState === WebSocket.OPEN) {
          socket.send(JSON.stringify({ type: 'AUTH_RESPONSE', payload: { nonce: clientNonce, proof } }));
        }
        return;
      }
      if (expectedProof && msg.type === 'AUTH_OK' && msg.payload?.proof === expectedProof) {
        clearTimeout(authTimeout);
        connected = true;
        pairingFailed = false;
        updateBadge();
        return;
      }
      invalidServerProof = true;
      socket.close();
    } catch {
      if (!connected) socket.close();
    }
  };

  socket.onclose = (event) => {
    clearTimeout(authTimeout);
    if (ws !== socket) return;
    pairingFailed = !connected && (invalidServerProof || event.code === 1008);
    connected = false;
    ws = null;
    updateBadge();
    if (!pairingFailed) scheduleReconnect();
  };
}

function scheduleReconnect() {
  clearTimeout(reconnectTimer);
  reconnectTimer = setTimeout(connectWebSocket, 3000);
}

function sendWs(type, payload, requestId, socket = ws) {
  if (connected && socket && socket === ws && socket.readyState === WebSocket.OPEN) {
    socket.send(JSON.stringify({ type, payload, requestId }));
  }
}

function updateBadge() {
  chrome.action.setBadgeText({ text: connected ? 'ON' : '' });
  chrome.action.setBadgeBackgroundColor({ color: connected ? '#16a34a' : '#64748b' });
}

const runningFlows = new Map();

async function runPageFlow(target, socket) {
  const { tabId, documentId, operation, flow, url, quizBindingId } = target;
  const bound = () => connected && ws === socket && quizBindingId && bindingFor(tabId, url)?.id === quizBindingId;
  if (!bound() || !documentId) throw Error('请重新绑定课程标签页');
  if (operation === 'stop') {
    runningFlows.delete(tabId);
    return '已停止后续步骤';
  }
  const previous = runningFlows.get(tabId);
  if (previous?.documentId === documentId && previous.url === url && previous.binding === quizBindingId)
    throw Error('已有流程在执行');
  const token = { documentId, url, binding: quizBindingId };
  runningFlows.set(tabId, token);
  const check = async () => {
    const frames = await chrome.webNavigation.getAllFrames({ tabId });
    if (!bound() || runningFlows.get(tabId) !== token
        || !frames?.some(f => f.frameId === 0 && f.documentId === documentId && f.url === url && f.documentLifecycle === 'active'))
      throw Error('流程已取消或页面已变更');
    if (currentFrames(tabId, frames).some(f => f.quizDetected)) throw Error('发现答题窗口，流程已停止');
  };
  try {
    await check();
    if (operation === 'pick') {
      await chrome.tabs.sendMessage(tabId, { type: 'START_PICK', payload: { targetType: 'flow' } }, { documentId });
      return '请在浏览器中点选按钮，Esc 取消';
    }
    const page = new URL(url);
    if (operation !== 'run' || flow?.page !== page.origin + page.pathname
        || !Array.isArray(flow.steps) || !flow.steps.length || flow.steps.length > 30) throw Error('流程与当前页面不匹配');
    for (const [index, step] of flow.steps.entries()) {
      const prefix = '第 ' + (index + 1) + ' 步';
      await check();
      if (step.kind === 'wait') {
        const ms = Number(step.target);
        if (!Number.isInteger(ms) || ms < 100 || ms > 15000) throw Error(prefix + '等待时间无效');
        await new Promise(resolve => setTimeout(resolve, ms));
        continue;
      }
      let result;
      for (let attempt = 0; attempt < 13; attempt++) {
        if (attempt) {
          await new Promise(resolve => setTimeout(resolve, 250));
          await check();
        }
        result = await chrome.tabs.sendMessage(tabId, { type: 'FLOW_STEP', payload: { step, url } }, { documentId });
        if (!result?.retry) break;
      }
      if (!result?.ok) throw Error(prefix + '停止，' + (result?.message || '请重新加载扩展和网页'));
    }
    await check();
    if (flow.play) {
      const video = currentFrames(tabId).find(f => f.documentId === tabFrameStates.get(tabId)?.videoDocumentId && f.videoFound);
      await chrome.tabs.sendMessage(tabId, { type: 'LOCATE_AND_PLAY', payload: { entryAlreadyOpened: true }, rulesByHost },
        { documentId: video?.documentId || documentId });
    }
    return flow.steps.length + ' 步已完成' + (flow.play ? '，已请求查找并播放' : '');
  } finally {
    if (runningFlows.get(tabId) === token) runningFlows.delete(tabId);
  }
}

async function handleDesktopCommand(msg, socket) {
  const { type, payload, requestId } = msg || {};
  if (type === 'PAGE_FLOW') {
    try {
      const message = await runPageFlow(payload, socket);
      sendWs('ACTION_RESULT', { action: type, ok: true, message }, requestId, socket);
    } catch (error) {
      sendWs('ACTION_RESULT', { action: type, ok: false, message: error.message }, requestId, socket);
    }
    return;
  }
  if (type === 'SYNC_RULES') {
    rulesByHost = Object.fromEntries((payload?.rules || [])
      .filter((rule) => rule?.host)
      .map((rule) => [rule.host.toLowerCase(), rule]));
    await chrome.storage.local.set({ rulesByHost });
    // 现有内容脚本在上报时也会收到规则，包含后台标签页。
    return;
  }

  if (type === 'SWITCH_NEXT') {
    if (typeof requestId === 'string' && !pendingSwitches.has(requestId)) {
      pendingSwitches.add(requestId);
      try {
        const result = await switchNext(payload, requestId);
        sendWs('ACTION_RESULT', { action: type, ...result }, requestId, socket);
      } catch {
        sendWs('ACTION_RESULT', { action: type, ok: false, retryable: true, message: '课程页面暂时无法接收切集指令' },
          requestId, socket);
      } finally {
        pendingSwitches.delete(requestId);
      }
    }
    return;
  }

  if (type === 'ANSWER_QUIZ') {
    let result = { ok: false, message: '原答题页面或绑定标签页已变更' };
    try {
      const liveFrames = await getBoundQuizFrames(payload);
      if (liveFrames && ws === socket) {
        const { tabId, quizDocumentId, quizId } = payload;
        const quiz = currentFrames(tabId, liveFrames).find((frame) => frame.documentId === quizDocumentId);
        if (quiz?.quizQuestion?.id === quizId) {
          result = await chrome.tabs.sendMessage(tabId, { type, payload, rulesByHost },
            { documentId: quizDocumentId }) ?? result;
        }
      }
    } catch {
      result = { ok: false, message: '答题窗口已离开或无法接收指令' };
    }
    sendWs('ACTION_RESULT', { action: type, ...result }, requestId, socket);
    return;
  }

  if (!['RESUME_VIDEO', 'LOCATE_AND_PLAY', 'START_PICK', 'REQUEST_DOM_SNAPSHOT'].includes(type)) return;
  const tabId = payload?.tabId ?? await resolveTargetTabId();
  if (tabId == null) {
    sendWs('ACTION_RESULT', { action: type, ok: false, message: '未找到可用的课程标签页' }, requestId, socket);
    return;
  }
  if (type === 'LOCATE_AND_PLAY') {
    const playerDocument = payload?.videoDocumentId || payload?.documentId;
    const target = playerDocument ? { documentId: playerDocument } : { frameId: 0 };
    const entry = tabFrameStates.get(tabId);
    const manual = payload?.userInitiated === true;
    const options = { ...payload, allowVideoEntry: manual || Boolean(bindingFor(tabId, payload?.url)),
      entryAlreadyOpened: !manual && Boolean(playerDocument && playerDocument === entry?.videoEntryDestination) };
    try {
      await chrome.tabs.sendMessage(tabId, { type, payload: options, rulesByHost }, target);
    } catch {
      sendWs('ACTION_RESULT', { action: type, ok: false, message: '课程页面暂时无法接收查找播放指令' }, requestId, socket);
      return;
    }
    return;
  }
  const frameId = type === 'RESUME_VIDEO' ? payload?.videoFrameId ?? 0 : 0;
  const documentId = type === 'RESUME_VIDEO' ? payload?.videoDocumentId : payload?.documentId;
  const options = documentId ? { documentId } : { frameId };
  try {
    await chrome.tabs.sendMessage(tabId, { type, payload, rulesByHost }, options);
  } catch {
    sendWs('ACTION_RESULT', { action: type, ok: false, message: '课程页面暂时无法接收指令' }, requestId, socket);
  }
}

function videoEntryRoute(url) {
  if (!httpOrigin(url)) return null;
  const parsed = new URL(url);
  parsed.hash = '';
  return parsed.href;
}

async function continueVideoEntry(tabId, entry, sender, status) {
  const pending = entry.pendingVideoEntry;
  if (!pending) return;
  const route = videoEntryRoute(status.url);
  if (Date.now() > pending.expires || pending.origin !== httpOrigin(route)
      || (pending.destination && sender.documentId !== pending.source && route !== pending.destination)) {
    entry.pendingVideoEntry = null;
    return;
  }
  if (sender.documentId === pending.source || currentFrames(tabId).some((frame) => frame.quizDetected)) return;
  entry.pendingVideoEntry = null;
  entry.videoEntryDestination = sender.documentId;
  try {
    await chrome.tabs.sendMessage(tabId, { type: 'LOCATE_AND_PLAY', payload: { entryAlreadyOpened: true }, rulesByHost },
      { documentId: sender.documentId });
  } catch {
    // 新文档可能已再次离开。
  }
}

function httpOrigin(url) {
  try {
    const parsed = new URL(url);
    return ['http:', 'https:'].includes(parsed.protocol) ? parsed.origin : null;
  } catch {
    return null;
  }
}

function bindingFor(tabId, url) {
  return manuallyPinnedTabId === tabId && quizBinding?.tabId === tabId
    && quizBinding.origin === httpOrigin(url) ? quizBinding : null;
}

async function getBoundQuizFrames(target) {
  if (!connected || !target?.quizBindingId || !target.documentId || !target.quizDocumentId
      || bindingFor(target.tabId, target.url)?.id !== target.quizBindingId) return null;
  const frames = await chrome.webNavigation.getAllFrames({ tabId: target.tabId });
  const top = frames?.find((frame) => frame.frameId === 0);
  if (!connected || top?.documentId !== target.documentId || top.documentLifecycle !== 'active' || top.url !== target.url
      || bindingFor(target.tabId, top.url)?.id !== target.quizBindingId
      || !frames.some((frame) => frame.documentId === target.quizDocumentId
        && frame.documentLifecycle === 'active')) return null;
  return frames;
}

async function switchNext(target, requestId) {
  const fail = (message, retryable = true) => ({ ok: false, message, retryable });
  if (!target?.documentId || !Number.isInteger(target.tabId)
      || (manuallyPinnedTabId != null && manuallyPinnedTabId !== target.tabId)) {
    return fail('目标课程标签页已变更', false);
  }

  const liveFrames = await chrome.webNavigation.getAllFrames({ tabId: target.tabId });
  const top = liveFrames?.find((frame) => frame.frameId === 0);
  if (top?.documentId !== target.documentId || top.url !== target.url) {
    return fail('目标课程页面已变更', false);
  }
  if (currentFrames(target.tabId, liveFrames).some((frame) => frame.quizDetected)) {
    return fail('检测到答题弹窗，暂缓切集');
  }
  const subframes = liveFrames.filter((frame) => frame.frameId !== 0 && frame.documentId);
  const quizzes = await Promise.all(subframes.map(({ documentId }) =>
    chrome.tabs.sendMessage(target.tabId, { type: 'CHECK_QUIZ', rulesByHost }, { documentId }).catch(() => false)));
  if (quizzes.some((found) => found === true)
      || currentFrames(target.tabId).some((frame) => frame.quizDetected)) {
    return fail('检测到答题弹窗，暂缓切集');
  }
  if (target.automatic) {
    const videoFrame = liveFrames.find((frame) => frame.frameId === target.videoFrameId);
    if (videoFrame?.documentId !== target.videoDocumentId || videoFrame.url !== target.videoUrl) {
      return fail('目标视频所在页面已变更', false);
    }
    if (videoFrame.frameId !== 0) {
      const verification = await chrome.tabs.sendMessage(target.tabId,
        { type: 'CHECK_VIDEO_ENDED', payload: target, rulesByHost }, { documentId: target.videoDocumentId });
      if (!verification?.ok) return verification || fail('无法确认目标视频已播完');
    }
  }
  if (manuallyPinnedTabId != null && manuallyPinnedTabId !== target.tabId) {
    return fail('目标课程标签页已变更', false);
  }
  return await chrome.tabs.sendMessage(target.tabId,
    { type: 'SWITCH_NEXT', payload: target, requestId, rulesByHost }, { documentId: target.documentId })
    || fail('课程页面未确认切集');
}

async function resolveTargetTabId() {
  const tabId = manuallyPinnedTabId ?? monitoredTabId;
  if (tabId != null) {
    try {
      await chrome.tabs.get(tabId);
      return tabId;
    } catch {
      forgetTab(tabId);
    }
  }
  const [activeTab] = await chrome.tabs.query({ active: true, lastFocusedWindow: true });
  return activeTab?.id ?? null;
}

function currentFrames(tabId, liveFrames) {
  const entry = tabFrameStates.get(tabId);
  if (!entry) return [];
  const now = Date.now();
  for (const [id, frame] of entry.frames) {
    if (now - frame.updatedAt >= FRAME_TTL_MS
        || (liveFrames && !liveFrames.some((live) => live.frameId === id && live.documentId === frame.documentId))) {
      entry.frames.delete(id);
    }
  }
  return Array.from(entry.frames.values());
}

function mergeAndReportTabState(tabId) {
  if (manuallyPinnedTabId != null && manuallyPinnedTabId !== tabId) return;
  const frames = currentFrames(tabId);
  const top = frames.find((frame) => frame.frameId === 0);
  if (!top) return;

  const entry = tabFrameStates.get(tabId);
  const videos = frames.filter((frame) => frame.videoFound);
  const video = videos.find((frame) => frame.frameId === entry.videoFrameId
    && frame.documentId === entry.videoDocumentId)
    || videos.find((frame) => !frame.paused && !frame.ended) || videos[0];
  entry.videoFrameId = video?.frameId;
  entry.videoDocumentId = video?.documentId;

  if (manuallyPinnedTabId == null && monitoredTabId !== tabId) {
    const monitored = currentFrames(monitoredTabId);
    if (monitored.some((frame) => frame.frameId === 0) && monitored.some((frame) => frame.videoFound)) return;
    if (video) monitoredTabId = tabId;
    else if (monitoredTabId != null || !top.activeTab) return;
  }

  const quiz = frames.find((frame) => frame.quizDetected);
  const answerable = frames.filter((frame) => frame.quizDetected && frame.quizQuestion);
  const binding = bindingFor(tabId, top.url);
  const quizTarget = binding && answerable.length === 1 ? answerable[0] : null;
  sendWs('STATUS_REPORT', {
    tabId,
    documentId: top.documentId,
    url: top.url,
    host: top.host,
    title: top.title,
    videoFound: Boolean(video),
    paused: Boolean(video?.paused),
    ended: Boolean(video?.ended),
    currentTime: video?.currentTime ?? 0,
    duration: video?.duration ?? 0,
    playbackRate: video?.playbackRate ?? 1,
    readyState: video?.readyState ?? 0,
    videoFrameId: video?.frameId,
    videoDocumentId: video?.documentId,
    videoUrl: video?.url,
    videoId: video?.videoId,
    quizDetected: Boolean(quiz),
    quizText: quiz?.quizText ?? '',
    quizBindingId: binding?.id,
    quizDocumentId: quizTarget?.documentId,
    quizQuestion: quizTarget?.quizQuestion,
    catalogCount: top.catalogCount,
    currentCatalogIndex: top.currentCatalogIndex,
    nextButtonFound: Boolean(top.nextButtonFound),
    videoEntryAllowed: Boolean(binding),
    frameType: video && video.frameId !== 0 ? 'iframe' : 'top'
  });
  if (!video && monitoredTabId === tabId && manuallyPinnedTabId == null) monitoredTabId = null;
}

function extractHost(url) {
  try {
    return new URL(url).hostname.toLowerCase();
  } catch {
    return '';
  }
}

async function handleRuntimeMessage(msg, sender) {
  await ready;
  if (sender.url === chrome.runtime.getURL('popup.html')) {
    switch (msg.type) {
      case 'POPUP_GET_STATE': {
        const tabId = await resolveTargetTabId();
        const tab = tabId == null ? null : await chrome.tabs.get(tabId).catch(() => null);
        return { connected, pairingFailed, paired: Boolean(pairingKey), wsPort, manuallyPinnedTabId,
          quizBound: Boolean(tab && bindingFor(tab.id, tab.url)),
          monitoredTabTitle: tab?.title || tab?.url || '' };
      }
      case 'POPUP_SET_CONNECTION': {
        const key = msg.pairingKey || pairingKey;
        if (!Number.isInteger(msg.port) || msg.port < 1024 || msg.port > 65535 || !HEX_256.test(key)) {
          return { ok: false };
        }
        await chrome.storage.local.set({ wsPort: msg.port, pairingKey: key });
        wsPort = msg.port;
        pairingKey = key;
        const previous = ws;
        ws = null;
        connected = false;
        pairingFailed = false;
        clearTimeout(reconnectTimer);
        previous?.close();
        updateBadge();
        connectWebSocket();
        return { ok: true };
      }
      case 'POPUP_PIN_CURRENT_TAB': {
        const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
        const origin = httpOrigin(tab?.url);
        if (!origin) return { ok: false };
        manuallyPinnedTabId = tab.id;
        monitoredTabId = tab.id;
        if (quizBinding) sendWs('QUIZ_BINDING_CLEARED');
        quizBinding = { tabId: tab.id, origin, id: crypto.randomUUID() };
        await Promise.all([chrome.storage.local.set({ manuallyPinnedTabId }),
          chrome.storage.session.set({ quizBinding })]);
        mergeAndReportTabState(tab.id);
        return { ok: true };
      }
      case 'POPUP_UNPIN_TAB': {
        const previous = manuallyPinnedTabId;
        manuallyPinnedTabId = null;
        monitoredTabId = null;
        await revokeQuizBinding();
        await chrome.storage.local.remove('manuallyPinnedTabId');
        if (previous != null) mergeAndReportTabState(previous);
        return { ok: true };
      }
    }
  }

  const tabId = sender.tab?.id;
  if (tabId == null || !sender.documentId || sender.documentLifecycle !== 'active') return;
  if (msg.type === 'GET_RULES') return { rulesByHost, topHost: extractHost(sender.tab.url) };
  if (msg.type === 'GET_PLAYER_DOCUMENT') return { documentId: sender.documentId };
  if (msg.type === 'VIDEO_ENTRY_OPENING') {
    if (sender.frameId !== 0 || currentFrames(tabId).some((frame) => frame.quizDetected)) return { ok: false };
    const pageUrl = sender.url || sender.tab.url;
    const origin = httpOrigin(pageUrl);
    const saved = msg.saved === true && rulesByHost[extractHost(pageUrl)]?.videoEntrySelector;
    if (!saved && msg.userInitiated !== true && !bindingFor(tabId, pageUrl)) return { ok: false };
    const destination = videoEntryRoute(msg.destination);
    if (!origin || (msg.destination && (!destination || httpOrigin(destination) !== origin))) return { ok: false };
    getTabEntry(tabId).pendingVideoEntry = { source: sender.documentId, origin,
      destination, expires: Date.now() + 15000 };
    return { ok: true };
  }
  if (msg.type === 'VIDEO_ENTRY_FINISHED') {
    const entry = tabFrameStates.get(tabId);
    if (sender.frameId === 0 && entry?.pendingVideoEntry?.source === sender.documentId) {
      entry.pendingVideoEntry = null;
    }
    return;
  }
  if (msg.type === 'CHECK_QUIZ_SUBMISSION') {
    return sender.documentId === msg.target?.quizDocumentId && tabId === msg.target.tabId
      && Boolean(await getBoundQuizFrames(msg.target));
  }
  if (msg.type === 'FRAME_STATUS') {
    const entry = getTabEntry(tabId);
    const committedDocument = entry.committedDocuments.get(sender.frameId);
    if (committedDocument && committedDocument !== sender.documentId) return;
    const active = runningFlows.get(tabId);
    if (active && (msg.payload.quizDetected || (sender.frameId === 0 && msg.payload.url !== active.url)))
      runningFlows.delete(tabId);
    const previous = entry.frames.get(sender.frameId);
    if (sender.frameId === 0 && previous && previous.documentId !== sender.documentId) {
      entry.frames.clear();
    }
    if (sender.frameId === 0 || msg.payload.videoFound || msg.payload.quizDetected) {
      entry.frames.set(sender.frameId, { ...msg.payload, frameId: sender.frameId,
        documentId: sender.documentId, activeTab: sender.tab.active, updatedAt: Date.now() });
    } else {
      entry.frames.delete(sender.frameId);
    }
    if (sender.frameId === 0) void continueVideoEntry(tabId, entry, sender, msg.payload);
    mergeAndReportTabState(tabId);
    return { rulesByHost, topHost: extractHost(sender.tab.url) };
  }
  if (msg.type === 'FRAME_GONE') {
    const entry = tabFrameStates.get(tabId);
    if (entry?.frames.get(sender.frameId)?.documentId === sender.documentId) {
      entry.frames.delete(sender.frameId);
      mergeAndReportTabState(tabId);
    }
    return;
  }
  if (msg.type === 'PICK_RESULT' || msg.type === 'DOM_SNAPSHOT_FOR_AI') {
    const payload = { ...msg.payload, host: extractHost(sender.tab.url) || msg.payload?.host || '' };
    if (msg.type === 'DOM_SNAPSHOT_FOR_AI') payload.url = sender.tab.url || payload.url || '';
    sendWs(msg.type, payload);
  } else if (msg.type === 'ACTION_RESULT') {
    sendWs('ACTION_RESULT', msg.payload);
  } else if (msg.type === 'IFRAME_PLAYER_SCROLLED') {
    if (!sender.documentId || typeof msg.documentId !== 'string') return;
    const liveFrames = await chrome.webNavigation.getAllFrames({ tabId }).catch(() => []);
    const player = liveFrames?.find((frame) => frame.documentId === msg.documentId
      && frame.documentLifecycle === 'active' && frame.parentDocumentId === sender.documentId);
    if (!player) return { ok: false };
    if (sender.frameId !== 0) {
      // 超星章节的外层课件和内层播放器各占一个文档，只允许这一层接续。
      const cards = liveFrames.find(frame => frame.documentId === sender.documentId
        && frame.parentFrameId === 0 && frame.documentLifecycle === 'active');
      const site = /^https:\/\/([\w-]+\.)*chaoxing\.com\//i;
      if (!site.test(sender.tab.url) || !site.test(cards?.url) || !site.test(player.url)
          || new URL(sender.tab.url).pathname !== '/mycourse/studentstudy'
          || !/^\/(mooc-ans\/)?knowledge\/cards$/.test(new URL(cards.url).pathname)
          || !new URL(player.url).pathname.startsWith('/ananas/modules/video/')
          || currentFrames(tabId).some(frame => frame.quizDetected)) return { ok: false };
    }
    return chrome.tabs.sendMessage(tabId, { type: 'LOCATE_AND_PLAY', payload: {}, rulesByHost },
      { documentId: player.documentId }).then(() => ({ ok: true }), () => ({ ok: false }));
  }
}

function getTabEntry(tabId) {
  let entry = tabFrameStates.get(tabId);
  if (!entry) {
    entry = { frames: new Map(), committedDocuments: new Map() };
    tabFrameStates.set(tabId, entry);
  }
  return entry;
}

function forgetTab(tabId) {
  runningFlows.delete(tabId);
  tabFrameStates.delete(tabId);
  if (monitoredTabId === tabId) monitoredTabId = null;
  if (manuallyPinnedTabId === tabId) {
    manuallyPinnedTabId = null;
    void revokeQuizBinding();
    chrome.storage.local.remove('manuallyPinnedTabId');
  }
}

async function revokeQuizBinding() {
  if (!quizBinding) return;
  quizBinding = null;
  sendWs('QUIZ_BINDING_CLEARED');
  await chrome.storage.session.remove('quizBinding');
}

chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
  handleRuntimeMessage(msg, sender).then(sendResponse, () => sendResponse());
  return true;
});

chrome.tabs.onRemoved.addListener((tabId) => ready.then(() => forgetTab(tabId)));
chrome.webNavigation.onCommitted.addListener(({ tabId, frameId, documentId, documentLifecycle, url }) => {
  if (documentLifecycle !== 'active') return;
  const entry = getTabEntry(tabId);
  if (frameId === 0) {
    runningFlows.delete(tabId);
    entry.frames.clear();
    entry.committedDocuments.clear();
    if (url) void ready.then(() => {
      if (quizBinding?.tabId === tabId && quizBinding.origin !== httpOrigin(url)) return revokeQuizBinding();
    });
  } else {
    const old = entry.frames.get(frameId);
    if (old && old.documentId !== documentId) {
      entry.frames.delete(frameId);
      mergeAndReportTabState(tabId);
    }
  }
  entry.committedDocuments.set(frameId, documentId);
});

chrome.alarms.onAlarm.addListener((alarm) => {
  if (alarm.name === KEEPALIVE_ALARM) ready.then(() => {
    if (!connected && !pairingFailed) connectWebSocket();
  });
});

const ready = init();
