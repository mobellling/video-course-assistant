(() => {
  const IS_TOP_FRAME = window === window.top;
  let rulesByHost = {};
  let topHost = location.hostname.toLowerCase();
  let trackedVideo = null;
  let videoId = null;
  const completedSwitches = new Map();
  let lastAutomaticSwitch = null;

  // 初始拉取已同步的站点规则
  chrome.runtime.sendMessage({ type: 'GET_RULES' }, updateRules);

  function getActiveRule() {
    const host = location.hostname.toLowerCase();
    if (Object.hasOwn(rulesByHost, topHost)) return rulesByHost[topHost];
    return Object.hasOwn(rulesByHost, host) ? rulesByHost[host] : null;
  }

  // ---- 1. 视频元素识别（支持普通 DOM 与开放 Shadow DOM） ----
  function queryAllVideos(root = document, acc = []) {
    const list = root.querySelectorAll('video');
    for (const v of list) acc.push(v);
    const all = root.querySelectorAll('*');
    for (const el of all) {
      if (el.shadowRoot) {
        queryAllVideos(el.shadowRoot, acc);
      }
    }
    return acc;
  }

  function findPrimaryVideo() {
    const rule = getActiveRule();
    if (rule?.videoSelector) {
      try {
        const el = document.querySelector(rule.videoSelector);
        if (el && el.tagName === 'VIDEO' && isVisible(el)) return el;
      } catch {}
    }

    const videos = queryAllVideos();
    if (videos.length === 0) return null;

    // 优先选择正在播放或面积最大的可见视频
    let best = null;
    let bestScore = -1;
    for (const v of videos) {
      if (!isVisible(v)) continue;
      const rect = v.getBoundingClientRect();
      const area = rect.width * rect.height;
      let score = area;
      if (!v.paused && !v.ended) score += 1e7;
      if (v.duration && v.duration > 5) score += 1e6;
      if (score > bestScore) {
        bestScore = score;
        best = v;
      }
    }
    return best;
  }

  // ---- 2. 目录与下一集按钮识别（规则优先 + 启发式兜底） ----
  const NEXT_BTN_PATTERNS = [
    /下一[节集个课讲章]/,
    /^下[节集]$/,
    /\bnext(\s*(lesson|video|chapter|episode|unit))?\b/i
  ];

  function isVisible(el) {
    if (!el || !el.getBoundingClientRect) return false;
    const style = window.getComputedStyle(el);
    if (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity) === 0) {
      return false;
    }
    const rect = el.getBoundingClientRect();
    return rect.width > 4 && rect.height > 4;
  }

  function findNextButton() {
    const rule = getActiveRule();
    if (rule?.nextButtonSelector) {
      try {
        const el = document.querySelector(rule.nextButtonSelector);
        if (el && isVisible(el)) return el;
      } catch {}
    }

    const candidates = document.querySelectorAll('button, a, [role="button"], .btn, [class*="next"]');
    for (const el of candidates) {
      if (!isVisible(el)) continue;
      const text = (el.innerText || el.getAttribute('title') || el.getAttribute('aria-label') || '').trim();
      if (text.length > 0 && text.length <= 24 && NEXT_BTN_PATTERNS.some((re) => re.test(text))) {
        return el;
      }
    }
    return null;
  }

  function findCatalogState() {
    const rule = getActiveRule();
    if (rule?.catalogItemSelector) {
      try {
        const items = Array.from(document.querySelectorAll(rule.catalogItemSelector)).filter(isVisible);
        if (items.length > 0) {
          const activeIndex = detectActiveIndex(items, rule.activeItemSelector);
          return { items, activeIndex };
        }
      } catch {}
    }

    // 启发式扫描常见课程目录列表
    const heuristicSelectors = [
      '[class*="catalog"] li',
      '[class*="chapter"] li',
      '[class*="playlist"] li',
      '[class*="course-list"] li',
      '[class*="lesson"] [class*="item"]',
      '[class*="section"] [class*="item"]'
    ];
    for (const sel of heuristicSelectors) {
      const items = Array.from(document.querySelectorAll(sel)).filter(isVisible);
      if (items.length >= 2) {
        const activeIndex = detectActiveIndex(items, null);
        if (activeIndex >= 0) {
          return { items, activeIndex };
        }
      }
    }
    return { items: [], activeIndex: -1 };
  }

  function detectActiveIndex(items, activeSelector) {
    if (activeSelector) {
      try {
        const activeEl = document.querySelector(activeSelector);
        if (activeEl) {
          const idx = items.findIndex((it) => it === activeEl || it.contains(activeEl));
          if (idx >= 0) return idx;
        }
      } catch {}
    }
    const activeRegex = /\b(active|current|playing|selected|on|cur)\b/i;
    for (let i = 0; i < items.length; i++) {
      const el = items[i];
      const cls = typeof el.className === 'string' ? el.className : '';
      if (activeRegex.test(cls) || el.getAttribute('aria-current') === 'true') {
        return i;
      }
      if (el.querySelector('[class*="active"], [class*="playing"], [class*="current"]')) {
        return i;
      }
    }
    return -1;
  }

  // ---- 3. 答题弹窗识别与选项 ----
  const QUIZ_KEYWORDS = /(随堂测验|随堂测试|弹出答题|视频答题|答题窗口|单选题|多选题|判断题|提交答案|请作答|请选择正确答案|\b(?:quiz|knowledge check|submit answers?)\b)/i;
  const QUIZ_OPTIONS = 'input[type="radio"], input[type="checkbox"], [role="radio"], [role="checkbox"]';
  const QUIZ_QUESTION = '[data-question], legend, .question-title, .question-stem, [class*="questionTitle"]';
  const QUIZ_SUBMIT = /^(提交|提交答案|确认提交|确认答案|submit(?: answers?)?)$/i;
  let activeQuiz = null;
  let quizActionInProgress = null;
  let submittedQuizId = null;

  function detectQuizModal() {
    const rule = getActiveRule();
    if (rule?.quizModalSelector) {
      try {
        const el = document.querySelector(rule.quizModalSelector);
        if (el && isVisible(el)) {
          return { detected: true, text: summarizeText(el.innerText, 80), element: el };
        }
      } catch {}
    }

    // 启发式：寻找可见的浮层/弹窗容器，且包含答题关键词与选项控件
    const modalSelectors = [
      'dialog[open]',
      '[role="dialog"]',
      '.el-dialog',
      '.ant-modal',
      '.modal',
      '[class*="dialog"]',
      '[class*="popup"]',
      '[class*="quiz"]',
      '[class*="question"]'
    ];
    const seen = new Set();
    for (const sel of modalSelectors) {
      const nodes = document.querySelectorAll(sel);
      for (const el of nodes) {
        if (seen.has(el) || !isVisible(el)) continue;
        seen.add(el);
        const style = window.getComputedStyle(el);
        const z = parseInt(style.zIndex, 10);
        const isOverlay = el.matches('dialog[open], [role="dialog"]')
          || style.position === 'fixed' || style.position === 'absolute' || (!isNaN(z) && z >= 10);
        if (!isOverlay) continue;

        const text = (el.innerText || '').trim();
        if (text.length < 4 || text.length > 3000) continue;
        const hasOptionInput = Boolean(el.querySelector(QUIZ_OPTIONS));
        if (QUIZ_KEYWORDS.test(text) && (hasOptionInput || text.includes('提交'))) {
          return { detected: true, text: summarizeText(text, 80), element: el };
        }
      }
    }
    return { detected: false, text: '' };
  }

  function normalizedText(text) {
    return (text || '').replace(/\s+/g, ' ').trim();
  }

  function isDisabled(element) {
    return Boolean(element.closest(':disabled, [aria-disabled="true"], [inert]'));
  }

  function isVisibleQuizControl(element) {
    return isVisible(element) && !element.closest?.('[hidden], [aria-hidden="true"]')
      && element.checkVisibility?.({ checkOpacity: true, checkVisibilityCSS: true }) !== false;
  }

  function describeQuizOption(control, modal, label) {
    const native = control.tagName === 'INPUT';
    if (!native && (control.closest('a[href]') || ['submit', 'reset'].includes(control.type)
        || !['true', 'false'].includes(control.getAttribute('aria-checked')))) return null;
    if (isDisabled(control)) return null;
    const parent = control.parentElement;
    const parentText = parent !== modal && parent?.querySelectorAll(QUIZ_OPTIONS).length === 1 ? parent.innerText : '';
    const labelledBy = (control.getAttribute('aria-labelledby') || '').split(/\s+/).filter(Boolean)
      .map((id) => control.ownerDocument.getElementById(id))
      .filter((element) => element && modal.contains(element))
      .map((element) => element.innerText).join(' ');
    const text = normalizedText(control.getAttribute('aria-label') || labelledBy || label?.innerText
      || control.innerText || parentText);
    const multiple = native ? control.type === 'checkbox' : control.getAttribute('role') === 'checkbox';
    return {
      control,
      text,
      multiple,
      checked: native ? control.checked : control.getAttribute('aria-checked') === 'true'
    };
  }

  function findQuizSubmit(modal) {
    const candidates = Array.from(modal.querySelectorAll('button, input[type="submit"], [role="button"]'))
      .filter((element) => isVisible(element) && !element.closest(QUIZ_OPTIONS)
        && !element.closest('a[href]') && element.type !== 'reset' && typeof element.click === 'function'
        && QUIZ_SUBMIT.test(normalizedText(element.getAttribute('aria-label') || element.innerText || element.value)));
    return candidates.length === 1 ? candidates[0] : null;
  }

  function readQuiz(modal) {
    if (!modal) {
      activeQuiz = null;
      return null;
    }
    const visibleControls = Array.from(modal.querySelectorAll(QUIZ_OPTIONS))
      .filter((control) => !control.parentElement?.closest(QUIZ_OPTIONS))
      .map((control) => ({
        control,
        label: Array.from(control.labels || []).find((element) => modal.contains(element) && isVisibleQuizControl(element))
      }))
      .filter(({ control, label }) => label || isVisibleQuizControl(control));
    const controls = visibleControls.map(({ control }) => control);
    const otherFields = modal.querySelectorAll('input:not([type="hidden"], [type="radio"], [type="checkbox"],'
      + ' [type="submit"], [type="button"], [type="reset"]), select, textarea, [contenteditable="true"]');
    if (Array.from(otherFields).some(isVisible)) return null;
    const options = visibleControls.map(({ control, label }) => describeQuizOption(control, modal, label));
    if (options.length < 2 || options.length > 12 || options.some((option) => !option?.text || option.text.length > 300)) {
      return null;
    }
    const multiple = options[0].multiple;
    if (options.some((option) => option.multiple !== multiple)) return null;
    const groups = new Set(controls.map((control) => control.closest('fieldset, [role="radiogroup"]')));
    const forms = new Set(controls.map((control) => control.form ?? control.closest('form')));
    const radioNames = new Set(controls.map((control) => control.name).filter(Boolean));
    const form = forms.values().next().value;
    if (groups.size > 1 || forms.size > 1 || (form && !modal.contains(form))
        || (!multiple && radioNames.size > 1)) return null;

    const labels = options.map((option) => option.text);
    if (new Set(labels).size !== labels.length) return null;
    const headings = Array.from(modal.querySelectorAll(QUIZ_QUESTION)).filter(isVisible);
    const distinctHeadings = new Set(headings.map((element) =>
      normalizedText(element.getAttribute('data-question') || element.innerText)).filter(Boolean));
    if (distinctHeadings.size > 1) return null;
    const lines = (modal.innerText || '').split(/\r?\n/).map(normalizedText).filter((line) =>
      line && !labels.includes(line) && !QUIZ_SUBMIT.test(line)
      && !/^(取消|关闭|随堂测验|随堂测试|单选题|多选题|判断题|请作答|close|cancel)$/i.test(line));
    const question = distinctHeadings.values().next().value || lines.join(' ');
    if (!question || question.length > 1000) return null;

    const fingerprint = JSON.stringify([location.href, question, multiple, labels]);
    if (activeQuiz?.fingerprint !== fingerprint) {
      activeQuiz = { fingerprint, id: crypto.randomUUID() };
    }
    return { id: activeQuiz.id, question, multiple, options, modal, form };
  }

  async function answerQuiz(target) {
    const fail = (message) => ({ ok: false, message });
    const quizId = target?.quizId;
    if (!quizId || quizActionInProgress || quizId === submittedQuizId) return fail('该题已处理或正在处理');
    const currentQuiz = () => readQuiz(detectQuizModal().element);
    let current = currentQuiz();
    if (current?.id !== quizId || current.options.some((option) => option.checked)) {
      return fail('题目已变更或已有选择');
    }
    const choices = target.choices;
    if (!Array.isArray(choices) || choices.length === 0 || new Set(choices).size !== choices.length
        || (!current.multiple && choices.length !== 1)
        || choices.some((index) => !Number.isInteger(index) || index < 1 || index > current.options.length)) {
      return fail('选项编号与当前题目不匹配');
    }
    quizActionInProgress = quizId;
    const readySubmit = (quiz) => {
      if (!quiz.options.every((option, index) => option.checked === choices.includes(index + 1))) return null;
      const submit = findQuizSubmit(quiz.modal);
      const form = submit?.form ?? submit?.closest('form');
      return submit && form === quiz.form && !isDisabled(submit) ? submit : null;
    };
    try {
      for (const index of choices) {
        current = currentQuiz();
        if (current?.id !== quizId) return fail('勾选时题目已变更');
        const option = current.options[index - 1];
        if (!option.checked) option.control.click();
      }
      for (let attempt = 0; attempt < 10; attempt++) {
        current = currentQuiz();
        if (current?.id !== quizId) return fail('提交前题目已变更');
        if (readySubmit(current)) {
          const authorized = await chrome.runtime.sendMessage({ type: 'CHECK_QUIZ_SUBMISSION', target });
          if (!authorized) return fail('课程标签页已解除绑定或发生变化');
          current = currentQuiz();
          if (current?.id !== quizId) return fail('提交前题目已变更');
          const submit = readySubmit(current);
          if (!submit) return fail('提交前选项或按钮已变更');
          submittedQuizId = quizId;
          submit.click();
          return { ok: true, message: '已勾选 AI 答案并点击提交' };
        }
        await new Promise((resolve) => setTimeout(resolve, 80));
      }
      return fail('页面尚未确认选项或没有可用的提交按钮，请查看当前答题窗口');
    } finally {
      quizActionInProgress = null;
    }
  }

  function summarizeText(str, maxLen) {
    const clean = (str || '').replace(/\s+/g, ' ').trim();
    return clean.length <= maxLen ? clean : clean.slice(0, maxLen) + '...';
  }

  // ---- 4. 状态采集与定期上报 ----
  function identifyVideo(video) {
    const src = video?.currentSrc || '';
    const replayed = trackedVideo?.ended && video && !video.ended && video.currentTime < 2;
    if (trackedVideo?.element !== video || trackedVideo?.src !== src || replayed) {
      videoId = video ? crypto.randomUUID() : null;
    }
    trackedVideo = { element: video, src, ended: Boolean(video?.ended) };
    return videoId;
  }

  function updateRules(response) {
    if (chrome.runtime.lastError || !response) return;
    if (response.rulesByHost) rulesByHost = response.rulesByHost;
    if (response.topHost) topHost = response.topHost;
  }

  function reportStatus() {
    const video = findPrimaryVideo();
    const quiz = detectQuizModal();
    const question = readQuiz(quiz.element);
    const nextBtn = IS_TOP_FRAME ? findNextButton() : null;
    const catalog = IS_TOP_FRAME ? findCatalogState() : { items: [], activeIndex: -1 };

    const payload = {
      url: location.href,
      host: location.hostname.toLowerCase(),
      title: document.title || '',
      videoFound: Boolean(video),
      videoId: identifyVideo(video),
      paused: video ? Boolean(video.paused) : false,
      ended: video ? Boolean(video.ended) : false,
      currentTime: video && isFinite(video.currentTime) ? video.currentTime : 0,
      duration: video && isFinite(video.duration) ? video.duration : 0,
      playbackRate: video ? video.playbackRate : 1,
      readyState: video ? video.readyState : 0,
      quizDetected: quiz.detected,
      quizText: quiz.text,
      quizQuestion: question && !question.options.some((option) => option.checked)
        ? { id: question.id, question: question.question, multiple: question.multiple,
            options: question.options.map((option) => option.text) }
        : null,
      catalogCount: catalog.items.length,
      currentCatalogIndex: catalog.activeIndex,
      nextButtonFound: Boolean(nextBtn)
    };

    chrome.runtime.sendMessage({
      type: 'FRAME_STATUS',
      payload
    }, updateRules);
  }

  setInterval(reportStatus, 1000);
  window.addEventListener('pagehide', () => {
    chrome.runtime.sendMessage({ type: 'FRAME_GONE' }, () => void chrome.runtime.lastError);
  });
  window.addEventListener('pageshow', reportStatus);

  // 监听 DOM 变化，第一时间捕捉弹出的答题窗口
  let mutationTimer = null;
  const observer = new MutationObserver(() => {
    if (mutationTimer) return;
    mutationTimer = setTimeout(() => {
      mutationTimer = null;
      reportStatus();
    }, 500);
  });
  if (document.body) {
    observer.observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['style', 'class'] });
  }

  // ---- 5. 切换下一集与恢复播放执行 ----
  function checkVideoEnded(target) {
    const video = findPrimaryVideo();
    if (target.videoUrl !== location.href || !video || identifyVideo(video) !== target.videoId) {
      return { ok: false, retryable: false, message: '目标视频已变更' };
    }
    if (!video.ended) return { ok: false, retryable: true, message: '目标视频尚未播完' };
    if (detectQuizModal().detected) return { ok: false, retryable: true, message: '检测到答题弹窗' };
    return { ok: true };
  }

  function executeSwitchNext(target, requestId) {
    if (!IS_TOP_FRAME || !requestId) return;
    if (completedSwitches.has(requestId)) return completedSwitches.get(requestId);
    if (target.url !== location.href) {
      return { ok: false, retryable: false, message: '目标课程页面已变更' };
    }
    if (target.automatic && lastAutomaticSwitch && lastAutomaticSwitch.videoId === target.videoId
        && lastAutomaticSwitch.url === target.url) return lastAutomaticSwitch.result;
    if (detectQuizModal().detected) {
      return { ok: false, retryable: true, message: '检测到答题弹窗' };
    }
    if (target.automatic && target.videoFrameId === 0) {
      const verification = checkVideoEnded(target);
      if (!verification.ok) return verification;
    }
    const { items, activeIndex } = findCatalogState();
    if (target.automatic && target.currentCatalogIndex >= 0 && target.currentCatalogIndex !== activeIndex) {
      return { ok: false, retryable: activeIndex < 0, message: '当前课程目录项无法确认' };
    }

    const nextBtn = findNextButton();
    const nextItem = activeIndex >= 0 ? items[activeIndex + 1] : null;
    const itemControl = nextItem?.querySelector('a, button') || nextItem;
    const canClick = (element) => typeof element?.click === 'function'
      && !element.closest(':disabled, [aria-disabled="true"], [inert]');
    const control = canClick(nextBtn) ? nextBtn : canClick(itemControl) ? itemControl : null;
    if (!control) {
      return { ok: false, retryable: true, message: '未找到可用的下一集按钮或目录下一节' };
    }

    control.click();
    const result = { ok: true, message: control === nextBtn
      ? '已点击下一集按钮' : `已点击目录第 ${activeIndex + 2} 节` };
    completedSwitches.set(requestId, result);
    if (target.automatic) lastAutomaticSwitch = { videoId: target.videoId, url: target.url, result };
    if (completedSwitches.size > 64) completedSwitches.delete(completedSwitches.keys().next().value);
    return result;
  }

  function executeResumeVideo() {
    const video = findPrimaryVideo();
    if (!video) return;
    const p = video.play();
    if (p && typeof p.then === 'function') {
      p.then(() => {
        chrome.runtime.sendMessage({
          type: 'ACTION_RESULT',
          payload: { action: 'RESUME_VIDEO', ok: true, message: '已恢复视频播放' }
        });
      }).catch((err) => {
        chrome.runtime.sendMessage({
          type: 'ACTION_RESULT',
          payload: { action: 'RESUME_VIDEO', ok: false, message: '浏览器拦截自动播放: ' + err.message }
        });
      });
    }
  }

  // ---- 5.5 上下滚动查找视频并自动点击播放 ----
  let activeLocate = null;
  let queuedLocate = null;
  let lastOpenedVideoEntryUrl;
  const VIDEO_ENTRY_NAMES = /^(?:(?:课程|学习|教学|授课|课件)?视频(?:课程|学习|教学|播放|讲解)?|(?:观看|打开|进入|切换到)(?:课程)?视频|课程录像|(?:(?:course|lecture) )?videos?|(?:watch(?: the)? video|video lessons?))$/i;
  const VIDEO_ENTRY_CONTROL = 'button, a[href], [role="tab"], [role="button"], [data-bs-toggle="tab"], [data-toggle="tab"]';
  const CHAOXING_TABS = '#mainid .prev_ul > li[role="option"][id^="dct"]';
  const isStudyPage = /(^|\.)chaoxing\.com$/i.test(location.hostname)
    && location.pathname === '/mycourse/studentstudy';

  function videoEntryLink(control) {
    try {
      const url = new URL(control.closest('a[href]')?.href);
      return ['http:', 'https:'].includes(url.protocol) && url.origin === location.origin ? url : null;
    } catch {
      return null;
    }
  }

  function canOpenVideoEntry(control) {
    if (!control || !isVisible(control) || isDisabled(control) || typeof control.click !== 'function'
        || control.closest('[role="dialog"], dialog, [aria-modal="true"]')
        || control.getAttribute('aria-current') === 'page' || control.getAttribute('aria-selected') === 'true'
        || control.matches('.active, .is-active, .selected') || control.parentElement?.matches('li.active')
        || (control.form && ['submit', 'reset'].includes(control.type))) return false;
    const link = control.closest('a[href]');
    return !link || (videoEntryLink(control) && !link.hasAttribute('download')
      && (!link.target || link.target.toLowerCase() === '_self'));
  }

  function findVideoEntry(allowHeuristics) {
    const selector = getActiveRule()?.videoEntrySelector;
    if (selector) {
      try {
        const matches = [...new Set(Array.from(document.querySelectorAll(selector), (node) =>
          node.closest(VIDEO_ENTRY_CONTROL) || node))].filter(canOpenVideoEntry);
        if (matches.length === 1) return { control: matches[0], saved: true };
      } catch {}
    }
    if (!allowHeuristics) return null;

    if (isStudyPage) {
      const tabs = Array.from(document.querySelectorAll(CHAOXING_TABS)).filter(isVisible);
      if (tabs.length) {
        const videos = tabs.filter(tab => VIDEO_ENTRY_NAMES.test(
          normalizedText(tab.innerText || tab.title).replace(/^\d+\s*/, '')));
        return videos.length === 1 && canOpenVideoEntry(videos[0])
          ? { control: videos[0], saved: false } : null;
      }
    }

    const candidates = Array.from(document.querySelectorAll(VIDEO_ENTRY_CONTROL)).filter((control) =>
      canOpenVideoEntry(control) && VIDEO_ENTRY_NAMES.test(normalizedText(
        control.getAttribute('aria-label') || control.innerText || control.getAttribute('title'))));
    const videoTabs = candidates.filter((control) => {
      const panelId = control.getAttribute('aria-controls') || videoEntryLink(control)?.hash.slice(1);
      return panelId && document.getElementById(panelId)?.querySelector('video, iframe');
    });
    const preferred = videoTabs.length ? videoTabs : candidates;
    return preferred.length === 1 ? { control: preferred[0], saved: false } : null;
  }

  const PLAY_BTN_SELECTORS = [
    '.vjs-big-play-button',
    '.plyr__control--overlaid',
    '.xgplayer-start',
    '.dplayer-play-icon',
    '.prism-big-play-btn',
    '.bilibili-player-video-btn-start',
    '[class*="big-play"]',
    '[class*="play-btn"]',
    '[class*="playBtn"]',
    '[aria-label*="播放"]',
    '[aria-label*="Play"]',
    '[title*="播放"]',
    '[title*="Play"]'
  ];

  function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
  }

  function clickNearbyPlayButton(video) {
    let container = video.parentElement;
    for (let depth = 0; depth < 4 && container && container !== document.body; depth++) {
      for (const sel of PLAY_BTN_SELECTORS) {
        try {
          const btn = container.querySelector(sel);
          if (btn && isVisible(btn)) {
            btn.click();
            return true;
          }
        } catch {}
      }
      container = container.parentElement;
    }
    return false;
  }

  function findLargePlayerIframe(canUse = () => true) {
    const iframes = Array.from(document.querySelectorAll('iframe'));
    let best = null;
    let bestArea = 0;
    for (const f of iframes) {
      if (!isVisible(f) || !canUse(f)) continue;
      const r = f.getBoundingClientRect();
      const area = r.width * r.height;
      if (r.width >= 240 && r.height >= 140 && area > bestArea) {
        bestArea = area;
        best = f;
      }
    }
    return best;
  }

  function findPlayerDocument(iframe) {
    const playerWindow = iframe.contentWindow;
    if (!playerWindow) return Promise.resolve(null);
    const nonce = crypto.randomUUID();
    return new Promise((resolve) => {
      const finish = (documentId) => {
        window.removeEventListener('message', receive);
        clearTimeout(timeout);
        clearInterval(retry);
        resolve(documentId);
      };
      const receive = (event) => {
        if (event.source === playerWindow && event.data?.type === 'COURSEHELPER_PLAYER_DOCUMENT'
            && event.data.nonce === nonce && typeof event.data.documentId === 'string') {
          finish(event.data.documentId);
        }
      };
      const request = () => playerWindow.postMessage({ type: 'COURSEHELPER_FIND_PLAYER_DOCUMENT', nonce }, '*');
      window.addEventListener('message', receive);
      const timeout = setTimeout(() => finish(null), 1500);
      const retry = setInterval(request, 250);
      request();
    });
  }

  if (!IS_TOP_FRAME) {
    window.addEventListener('message', async (event) => {
      if (event.source !== window.parent || event.data?.type !== 'COURSEHELPER_FIND_PLAYER_DOCUMENT'
          || typeof event.data.nonce !== 'string') return;
      try {
        const frame = await chrome.runtime.sendMessage({ type: 'GET_PLAYER_DOCUMENT' });
        if (frame?.documentId) {
          event.source.postMessage({
            type: 'COURSEHELPER_PLAYER_DOCUMENT', nonce: event.data.nonce, documentId: frame.documentId
          }, event.origin === 'null' ? '*' : event.origin);
        }
      } catch {
        // 文档可能已离开页面。
      }
    });
  }

  async function scrollAndPlayVideo(video) {
    video.scrollIntoView({ behavior: 'smooth', block: 'center' });
    await sleep(300);

    if (!video.paused && !video.ended) {
      chrome.runtime.sendMessage({
        type: 'ACTION_RESULT',
        payload: { action: 'LOCATE_AND_PLAY', ok: true, message: '已定位视频（当前已在播放中）' }
      });
      return true;
    }

    // 1. 优先尝试点击播放器自带的大播放按钮
    clickNearbyPlayButton(video);
    await sleep(200);
    if (!video.paused && !video.ended) {
      chrome.runtime.sendMessage({
        type: 'ACTION_RESULT',
        payload: { action: 'LOCATE_AND_PLAY', ok: true, message: '已滚到视频位置并点击播放按钮开始播放' }
      });
      return true;
    }

    // 2. 直接调用 video.play()
    try {
      await video.play();
      chrome.runtime.sendMessage({
        type: 'ACTION_RESULT',
        payload: { action: 'LOCATE_AND_PLAY', ok: true, message: '已滚到视频位置并开始播放' }
      });
      return true;
    } catch (err) {
      // 3. 尝试点击视频本体后静音兜底（应对浏览器自动播放策略拦截）
      try { video.click(); } catch {}
      await sleep(150);
      if (!video.paused && !video.ended) {
        chrome.runtime.sendMessage({
          type: 'ACTION_RESULT',
          payload: { action: 'LOCATE_AND_PLAY', ok: true, message: '已点击视频区域开始播放' }
        });
        return true;
      }
      try {
        video.muted = true;
        await video.play();
        chrome.runtime.sendMessage({
          type: 'ACTION_RESULT',
          payload: { action: 'LOCATE_AND_PLAY', ok: true, message: '浏览器拦截有声自动播放，已自动静音并开始播放' }
        });
        return true;
      } catch (err2) {
        chrome.runtime.sendMessage({
          type: 'ACTION_RESULT',
          payload: { action: 'LOCATE_AND_PLAY', ok: false, message: '已定位到视频但浏览器拦截播放: ' + (err2?.message || err?.message) }
        });
        return false;
      }
    }
  }

  async function playInIframe(iframe) {
    iframe.scrollIntoView({ behavior: 'smooth', block: 'center' });
    const documentId = await findPlayerDocument(iframe);
    if (!documentId) return false;
    const result = await chrome.runtime.sendMessage({ type: 'IFRAME_PLAYER_SCROLLED', documentId });
    return Boolean(result?.ok);
  }

  async function openVideoEntry(allowHeuristics, userInitiated) {
    if (!userInitiated && lastOpenedVideoEntryUrl === location.href) return false;
    const pageUrl = location.href;
    if (isStudyPage && allowHeuristics) {
      // 章节内容通过异步请求填入，首份状态可能早于页签。
      for (let i = 0; i < 20 && !document.querySelector(CHAOXING_TABS); i++) {
        await sleep(200);
        if (location.href !== pageUrl || detectQuizModal().detected || findPrimaryVideo()) return false;
      }
    }
    const match = findVideoEntry(allowHeuristics);
    if (!match) return false;
    const entry = match.control;
    const existingFrames = new Map(Array.from(document.querySelectorAll('iframe'))
      .filter(isVisible).map((frame) => [frame, frame.src]));
    const linkUrl = videoEntryLink(entry);
    const registered = await chrome.runtime.sendMessage({ type: 'VIDEO_ENTRY_OPENING', destination: linkUrl?.href,
      userInitiated, saved: match.saved });
    if (!registered?.ok) return false;
    let waitingForNavigation = false;
    const cards = isStudyPage && document.querySelector('#mainid iframe#iframe');
    let cardsLoaded = false;
    const onCardsLoad = () => { cardsLoaded = true; };
    try {
      if (location.href !== pageUrl || detectQuizModal().detected || !canOpenVideoEntry(entry)
          || findVideoEntry(allowHeuristics)?.control !== entry) return false;
      const existingVideo = findPrimaryVideo();
      if (existingVideo) return await scrollAndPlayVideo(existingVideo);
      lastOpenedVideoEntryUrl = pageUrl;
      if (cards) cards.addEventListener('load', onCardsLoad);
      entry.click();

      // SPA 切换可能异步挂载播放器，完整导航由后台在新文档继续。
      for (let attempt = 0; attempt < 20; attempt++) {
        if (detectQuizModal().detected) return false;
        const video = findPrimaryVideo();
        if (video) return await scrollAndPlayVideo(video);
        const player = findLargePlayerIframe((frame) => frame === cards
          ? cardsLoaded : existingFrames.get(frame) !== frame.src);
        if (player) {
          existingFrames.set(player, player.src);
          if (await playInIframe(player)) return true;
        }
        await sleep(250);
      }
      waitingForNavigation = linkUrl && (linkUrl.pathname !== location.pathname || linkUrl.search !== location.search);
      return false;
    } finally {
      if (cards) cards.removeEventListener('load', onCardsLoad);
      if (!waitingForNavigation) {
        chrome.runtime.sendMessage({ type: 'VIDEO_ENTRY_FINISHED' }, () => void chrome.runtime.lastError);
      }
    }
  }

  async function executeLocateAndPlay(options = {}) {
    if (activeLocate) {
      if (!activeLocate.allowVideoEntry && options.allowVideoEntry && !options.entryAlreadyOpened) {
        queuedLocate = { options, url: location.href };
      }
      return;
    }
    activeLocate = options;
    try {
      if (detectQuizModal().detected) return;
      // 情况 1：当前 frame 已经存在 video，直接滚到中央并点击播放
      let video = findPrimaryVideo();
      if (video) {
        await scrollAndPlayVideo(video);
        return;
      }

      // 子帧可能刚刚加载，等待播放器挂载。
      if (!IS_TOP_FRAME) {
        const cards = /(^|\.)chaoxing\.com$/i.test(location.hostname)
          && /^\/(mooc-ans\/)?knowledge\/cards$/.test(location.pathname);
        for (let attempt = 0; attempt < 10; attempt++) {
          await sleep(250);
          if (detectQuizModal().detected) return;
          video = findPrimaryVideo();
          if (video) {
            await scrollAndPlayVideo(video);
            return;
          }
          if (cards) {
            const players = Array.from(document.querySelectorAll('iframe[src*="/ananas/modules/video/"]')).filter(isVisible);
            if (players.length === 1 && await playInIframe(players[0])) return;
          }
        }
        return;
      }

      if (!options.entryAlreadyOpened && await openVideoEntry(options.allowVideoEntry, options.userInitiated)) return;
      if (detectQuizModal().detected) return;

      // 情况 2：Top Frame 中暂未发现 video，分段向下再向上滚动以触发底端/懒加载视频或播放器 iframe
      const step = Math.max(320, Math.floor(window.innerHeight * 0.75));
      const maxSteps = 25;

      // 向下扫描到底部
      for (let i = 0; i < maxSteps; i++) {
        video = findPrimaryVideo();
        if (video) {
          await scrollAndPlayVideo(video);
          return;
        }
        const beforeY = window.scrollY;
        window.scrollBy({ top: step, behavior: 'smooth' });
        await sleep(350);
        if (Math.abs(window.scrollY - beforeY) < 10) break;
      }

      // 到达底部后检查一次，再向上回扫
      for (let i = 0; i < maxSteps; i++) {
        video = findPrimaryVideo();
        if (video) {
          await scrollAndPlayVideo(video);
          return;
        }
        const beforeY = window.scrollY;
        window.scrollBy({ top: -step, behavior: 'smooth' });
        await sleep(300);
        if (window.scrollY <= 5 || Math.abs(window.scrollY - beforeY) < 10) break;
      }

      // 情况 3：视频可能嵌在页面中/底端的大型跨域 iframe 里，将其滚到中央并通知子 iframe 播放
      const playerIframe = findLargePlayerIframe();
      if (playerIframe && await playInIframe(playerIframe)) return;

      chrome.runtime.sendMessage({
        type: 'ACTION_RESULT',
        payload: { action: 'LOCATE_AND_PLAY', ok: false, message: '已上下扫描整页，暂未发现可播放的视频元素' }
      });
    } finally {
      activeLocate = null;
      const queued = queuedLocate;
      queuedLocate = null;
      if (queued?.url === location.href) await executeLocateAndPlay(queued.options);
    }
  }

  // ---- 6. 网页元素点选录制（0 AI 适配任意网站） ----
  let pickState = null;
  const FLOW_CONTROL = VIDEO_ENTRY_CONTROL + ', [role="option"], [onclick], summary, input[type="button"]';

  function flowLabel(el) {
    return normalizedText(el.innerText || el.getAttribute('aria-label') || el.title
      || (el.type === 'button' ? el.value : '')).replace(/^(\d+)\s+(?=视频$)/, '$1');
  }

  function executeFlowStep({ step, url }) {
    const fail = (message, retry = false) => ({ ok: false, message, retry });
    if (!IS_TOP_FRAME || url !== location.href || detectQuizModal().detected || pickState)
      return fail('页面已变更、正在点选或出现答题窗口');
    if (step.kind === 'scroll') {
      const top = Number(step.target);
      if (!Number.isInteger(top) || !top || Math.abs(top) > 5000) return fail('滚动距离无效');
      window.scrollBy({ top, behavior: 'instant' });
      return { ok: true };
    }
    const label = normalizedText(step.label).replace(/^(\d+)\s+(?=视频$)/, '$1');
    if (!label) return fail('未设置按钮文字');
    let el;
    if (step.kind === 'point') {
      const xy = step.target.split(',').map(Number);
      if (xy.length !== 2 || !xy.every(n => n >= 0 && n < 100)) return fail('位置无效');
      el = document.elementFromPoint(window.innerWidth * xy[0] / 100, window.innerHeight * xy[1] / 100)?.closest(FLOW_CONTROL);
    } else if (step.kind === 'click') {
      let matches;
      try {
        matches = Array.from(document.querySelectorAll(step.target))
          .filter(node => isVisible(node) && flowLabel(node) === label);
      } catch { return fail('CSS 选择器无效'); }
      if (matches.length > 1) return fail('找到多个同名目标，请重新点选');
      el = matches[0];
    } else return fail('未知操作');
    if (!el || !isVisible(el) || flowLabel(el) !== label) return fail('找不到匹配的按钮「' + label + '」', true);
    if (!el.matches(FLOW_CONTROL) || isDisabled(el) || el.closest('form, dialog, [role="dialog"], [aria-modal="true"], [contenteditable="true"]')
        || (el.form && ['submit','reset'].includes(el.type))
        || /提交|支付|购买|删除|注销|退出|下单|submit|delete|purchase|checkout|sign out/i.test(label))
      return fail('该控件不可操作或属于受保护区域');
    const link = el.closest('a[href]');
    if (link && (!videoEntryLink(el) || link.hasAttribute('download') || (link.target && link.target !== '_self')))
      return fail('不能打开跨站链接、下载或新窗口');
    if (el.matches('[aria-selected="true"], [role="option"].active, [role="tab"].active')) return { ok: true };
    if (step.kind === 'click') el.scrollIntoView({ block: 'center', behavior: 'instant' });
    el.click();
    return { ok: true };
  }

  function startElementPicker(targetType) {
    stopElementPicker();
    if (!IS_TOP_FRAME && targetType !== 'video') return;

    const labelMap = {
      flow: '流程按钮',
      video: '视频播放器',
      catalog: '课程目录中的任意一节',
      nextButton: '下一集按钮',
      videoEntry: '视频页签或视频入口',
      quizModal: '弹出答题窗口'
    };

    const overlay = document.createElement('div');
    overlay.style.cssText = 'position:fixed;pointer-events:none;z-index:2147483646;border:2px solid #2563eb;background:rgba(37,99,235,0.12);transition:all 0.05s;';
    const tip = document.createElement('div');
    tip.style.cssText = 'position:fixed;top:12px;left:50%;transform:translateX(-50%);z-index:2147483647;background:#1e293b;color:#fff;padding:8px 16px;border-radius:8px;font-size:13px;font-family:sans-serif;box-shadow:0 4px 12px rgba(0,0,0,0.25);';
    tip.textContent = `点选模式：请点击页面上的「${labelMap[targetType] || targetType}」（按 ESC 取消）`;
    document.documentElement.appendChild(overlay);
    document.documentElement.appendChild(tip);

    const onMouseMove = (e) => {
      const el = document.elementFromPoint(e.clientX, e.clientY);
      if (!el || el === overlay || el === tip) return;
      const rect = el.getBoundingClientRect();
      overlay.style.left = rect.left + 'px';
      overlay.style.top = rect.top + 'px';
      overlay.style.width = rect.width + 'px';
      overlay.style.height = rect.height + 'px';
    };

    const onClick = (e) => {
      e.preventDefault();
      e.stopPropagation();
      const target = targetType === 'flow' ? e.target.closest(FLOW_CONTROL)
        : targetType === 'videoEntry' ? e.target.closest(VIDEO_ENTRY_CONTROL) || e.target : e.target;
      if (!target || (targetType === 'flow' && !flowLabel(target))) {
        tip.textContent = '请点选带文字或无障碍名称的按钮（Esc 取消）';
        return;
      }
      const selector = generateSelector(target, targetType === 'catalog');
      stopElementPicker();
      chrome.runtime.sendMessage({
        type: 'PICK_RESULT',
        payload: {
          host: location.hostname.toLowerCase(),
          ...(targetType === 'flow' ? { label: flowLabel(target), page: location.origin + location.pathname } : {}),
          targetType,
          selector
        }
      });
    };

    const onKeyDown = (e) => {
      if (e.key === 'Escape') {
        stopElementPicker();
      }
    };

    document.addEventListener('mousemove', onMouseMove, true);
    document.addEventListener('click', onClick, true);
    document.addEventListener('keydown', onKeyDown, true);
    pickState = { overlay, tip, onMouseMove, onClick, onKeyDown };
  }

  function stopElementPicker() {
    if (!pickState) return;
    document.removeEventListener('mousemove', pickState.onMouseMove, true);
    document.removeEventListener('click', pickState.onClick, true);
    document.removeEventListener('keydown', pickState.onKeyDown, true);
    pickState.overlay.remove();
    pickState.tip.remove();
    pickState = null;
  }

  function generateSelector(el, generalizeForList) {
    if (!el || el.nodeType !== 1) return '';
    // 如果点选的是目录项里的内部文字 span，向上寻找最近的 li 或同类兄弟较多的容器项
    let node = el;
    if (generalizeForList) {
      let cur = el;
      for (let depth = 0; depth < 4 && cur && cur.parentElement; depth++) {
        const tag = cur.tagName.toLowerCase();
        const siblings = Array.from(cur.parentElement.children).filter((c) => c.tagName === cur.tagName);
        if (tag === 'li' || siblings.length >= 2) {
          node = cur;
          break;
        }
        cur = cur.parentElement;
      }
      const parent = node.parentElement;
      const tag = node.tagName.toLowerCase();
      const cls = cleanClasses(node).slice(0, 2).map((c) => '.' + CSS.escape(c)).join('');
      if (parent && parent.id && !/^\d/.test(parent.id)) {
        return `#${CSS.escape(parent.id)} > ${tag}${cls}`;
      }
      const parentCls = parent ? cleanClasses(parent).slice(0, 2).map((c) => '.' + CSS.escape(c)).join('') : '';
      return parentCls ? `${parentCls} > ${tag}${cls}` : `${tag}${cls}`;
    }

    if (node.id && !/^\d/.test(node.id)) {
      return '#' + CSS.escape(node.id);
    }
    const parts = [];
    let cur = node;
    for (let i = 0; i < 4 && cur && cur.nodeType === 1 && cur.tagName !== 'HTML'; i++) {
      let part = cur.tagName.toLowerCase();
      if (cur.id && !/^\d/.test(cur.id)) {
        parts.unshift('#' + CSS.escape(cur.id));
        break;
      }
      const classes = cleanClasses(cur).slice(0, 2);
      if (classes.length > 0) {
        part += classes.map((c) => '.' + CSS.escape(c)).join('');
      }
      parts.unshift(part);
      cur = cur.parentElement;
    }
    return parts.join(' > ');
  }

  function cleanClasses(el) {
    if (!el || typeof el.className !== 'string') return [];
    return el.className
      .split(/\s+/)
      .filter((c) => c && c.length < 40 && !/^(active|current|playing|selected|hover|focus)$/i.test(c));
  }

  // ---- 7. 精简 DOM 摘要采集（供 AI API 兜底识别选择器） ----
  function collectCompactDomSummary() {
    const lines = [];
    const pushLine = (str) => {
      if (lines.length < 140) lines.push(str);
    };

    const describeEl = (el) => {
      const tag = el.tagName.toLowerCase();
      const id = el.id ? `#${el.id}` : '';
      const cls = typeof el.className === 'string'
        ? el.className.trim().split(/\s+/).filter(Boolean).slice(0, 3).map((c) => '.' + c).join('')
        : '';
      const text = summarizeText(el.innerText || el.getAttribute('aria-label') || el.getAttribute('title') || '', 36);
      return `<${tag}${id}${cls}>${text ? ' "' + text + '"' : ''}`;
    };

    const videos = queryAllVideos();
    pushLine(`[VIDEOS: ${videos.length}]`);
    videos.slice(0, 3).forEach((v) => pushLine('  ' + describeEl(v)));

    pushLine('[BUTTONS / NEXT CANDIDATES]');
    document.querySelectorAll('button, a, [role="button"]').forEach((el) => {
      if (!isVisible(el)) return;
      const t = (el.innerText || el.getAttribute('title') || '').trim();
      if (t && t.length <= 25 && /(下|next|节|集|播放|继续|提交)/i.test(t)) {
        pushLine('  ' + describeEl(el));
      }
    });

    pushLine('[LIST / CATALOG CONTAINERS]');
    document.querySelectorAll('ul, ol, [class*="catalog"], [class*="chapter"], [class*="list"], [class*="menu"]').forEach((el) => {
      if (!isVisible(el)) return;
      const childCount = el.children.length;
      if (childCount >= 2 && childCount <= 200) {
        const firstChild = el.children[0];
        pushLine(`  container(${childCount} items): ${describeEl(el)} -> child: ${firstChild ? describeEl(firstChild) : ''}`);
      }
    });

    pushLine('[VISIBLE MODALS / DIALOGS]');
    document.querySelectorAll('[role="dialog"], [class*="modal"], [class*="dialog"], [class*="popup"], [class*="quiz"]').forEach((el) => {
      if (!isVisible(el)) return;
      pushLine('  ' + describeEl(el));
    });

    return lines.join('\n').slice(0, 6000);
  }

  // ---- 8. 接收 background.js 转发的桌面端指令 ----
  chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
    if (!msg || !msg.type) return;
    if (msg.rulesByHost) rulesByHost = msg.rulesByHost;

    switch (msg.type) {
      case 'FLOW_STEP':
        sendResponse(executeFlowStep(msg.payload));
        break;
      case 'SWITCH_NEXT':
        sendResponse(executeSwitchNext(msg.payload, msg.requestId));
        break;
      case 'CHECK_VIDEO_ENDED':
        sendResponse(checkVideoEnded(msg.payload));
        break;
      case 'CHECK_QUIZ':
        sendResponse(detectQuizModal().detected);
        break;
      case 'ANSWER_QUIZ':
        answerQuiz(msg.payload).then(sendResponse, () =>
          sendResponse({ ok: false, message: '页面无法勾选或提交当前题目' }));
        return true;
      case 'RESUME_VIDEO':
        executeResumeVideo();
        break;
      case 'LOCATE_AND_PLAY':
        executeLocateAndPlay(msg.payload ?? {}).catch(() => chrome.runtime.sendMessage({
          type: 'ACTION_RESULT', payload: { action: 'LOCATE_AND_PLAY', ok: false, message: '查找视频时页面已变更或暂时无法操作' }
        }));
        break;
      case 'START_PICK':
        startElementPicker(msg.payload?.targetType || 'catalog');
        break;
      case 'REQUEST_DOM_SNAPSHOT':
        if (IS_TOP_FRAME) {
          chrome.runtime.sendMessage({
            type: 'DOM_SNAPSHOT_FOR_AI',
            payload: {
              host: location.hostname.toLowerCase(),
              url: location.href,
              domSummary: collectCompactDomSummary()
            }
          });
        }
        break;
    }
  });
})();
