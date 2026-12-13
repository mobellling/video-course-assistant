package com.coursehelper.service;

import com.coursehelper.config.ConfigStore;
import com.coursehelper.model.AppConfig;
import com.coursehelper.model.PlaybackStatus;
import com.coursehelper.model.QuizQuestion;
import com.coursehelper.model.SiteRule;
import com.coursehelper.model.PageFlow;
import com.coursehelper.model.WsMessage;
import com.coursehelper.server.BridgeWebSocketServer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.java_websocket.WebSocket;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 核心播放监测与联动状态机：
 * 1. 判断视频播放是否正常（播放中 / 暂停 / 卡顿 / 播完 / 出现答题弹窗）
 * 2. 检测到答题弹窗时暂停自动切集并触发声音+桌面提醒，等用户手动答完后自动恢复
 * 3. 视频正常播放完毕后自动通知浏览器插件切换下一集（带防抖冷却）
 * 4. 协调点选录制规则保存与 AI API 选择器识别兜底
 */
public class PlaybackMonitorService {
    private static final long SWITCH_COOLDOWN_MS = 6000L;
    private static final long SWITCH_ACK_TIMEOUT_MS = 10000L;
    private static final int MAX_SWITCH_ATTEMPTS = 3;
    private static final long STALL_ALERT_COOLDOWN_MS = 20000L;
    private static final int MAX_QUIZ_ATTEMPTS = 3;
    private static final int MAX_REMEMBERED_QUIZZES = 256;

    private final ConfigStore configStore;
    private final AlertService alertService;
    private final AiSelectorService aiSelectorService;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService aiExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ai-selector-worker");
        t.setDaemon(true);
        return t;
    });

    private final Object serverLifecycle = new Object();
    private volatile BridgeWebSocketServer wsServer;

    // 状态机跟踪字段
    private volatile PlaybackStatus latestStatus = new PlaybackStatus();
    private WebSocket latestConnection;
    private VideoTarget lastVideo;
    private String lastAutoLocateKey = "";
    private double lastObservedTime = -1;
    private long lastProgressAdvanceMs = 0;
    private long lastStallAlertMs = 0;
    private boolean quizAlertActive = false;
    private final Map<VideoTarget, SwitchAttempt> switchAttempts = new LinkedHashMap<>();
    private final Map<WebSocket, QuizTarget> activeQuizzes = new HashMap<>();
    private final Map<QuizTarget, QuizAttempt> quizAttempts = new LinkedHashMap<>();

    private record QuizTarget(WebSocket connection, int tabId, String documentId, String url,
                              String quizDocumentId, String quizBindingId, String quizId) {}

    private static class QuizAttempt {
        int count;
        boolean running;
        boolean finished;
        long retryAt;
    }

    private record VideoTarget(WebSocket connection, Integer tabId, String documentId, String url,
                               String videoDocumentId, String videoId) {
        VideoTarget(WebSocket connection, PlaybackStatus status) {
            this(connection, status.getTabId(), status.getDocumentId(), status.getUrl(),
                    status.getVideoDocumentId(), status.getVideoId());
        }
    }

    private static class SwitchAttempt {
        final String requestId = UUID.randomUUID().toString();
        int count;
        long lastSentAt;
        boolean awaiting;
        boolean finished;
    }

    // UI 回调
    private Consumer<PlaybackStatus> statusListener;
    private Consumer<String> logListener;
    private Consumer<Boolean> connectionListener;
    private Runnable startupFailure;

    public void setStartupFailure(Runnable listener) {
        startupFailure = listener;
    }
    private Consumer<String> quizBannerListener;
    private Runnable rulesChangedListener;
    private volatile Consumer<JsonNode> flowListener;
    public void setFlowListener(Consumer<JsonNode> listener) { flowListener = listener; }

    public PlaybackMonitorService(ConfigStore configStore, AlertService alertService, AiSelectorService aiSelectorService) {
        this.configStore = configStore;
        this.alertService = alertService;
        this.aiSelectorService = aiSelectorService;
    }

    public void setStatusListener(Consumer<PlaybackStatus> statusListener) {
        this.statusListener = statusListener;
    }

    public void setLogListener(Consumer<String> logListener) {
        this.logListener = logListener;
    }

    public void setConnectionListener(Consumer<Boolean> connectionListener) {
        this.connectionListener = connectionListener;
    }

    public void setQuizBannerListener(Consumer<String> quizBannerListener) {
        this.quizBannerListener = quizBannerListener;
    }

    public void setRulesChangedListener(Runnable rulesChangedListener) {
        this.rulesChangedListener = rulesChangedListener;
    }

    public void startServer() {
        synchronized (serverLifecycle) {
            stopServer();
            int port = configStore.getConfig().getWsPort();
            BridgeWebSocketServer server = new BridgeWebSocketServer(port, configStore.getPairingKey());
            server.setLogListener(this::emitLog);
            server.setStartupFailure(() -> {
                if (wsServer == server && startupFailure != null) startupFailure.run();
            });
            server.setConnectionListener(connected -> {
                if (wsServer != server) return;
                if (connectionListener != null) connectionListener.accept(connected);
                if (connected) pushAllRulesToExtension();
            });
            server.setMessageListener(this::handleWsMessage);
            wsServer = server;
            server.start();
        }
    }

    public void stopServer() {
        synchronized (serverLifecycle) {
            BridgeWebSocketServer server = wsServer;
            wsServer = null;
            if (server != null) {
                if (connectionListener != null) connectionListener.accept(false);
                try {
                    server.stop(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    public void shutdown() {
        stopServer();
        aiExecutor.shutdownNow();
        alertService.shutdown();
    }

    public PlaybackStatus getLatestStatus() {
        return latestStatus;
    }

    private void handleWsMessage(WebSocket conn, WsMessage msg) {
        BridgeWebSocketServer server = wsServer;
        if (server == null || !server.isPaired(conn) || msg == null || msg.getType() == null) {
            return;
        }
        String type = msg.getType();
        JsonNode payload = msg.getPayload();

        switch (type) {
            case "STATUS_REPORT" -> handleStatusReport(conn, payload);
            case "QUIZ_BINDING_CLEARED" -> clearQuizBinding(conn);
            case "PICK_RESULT" -> {
                if ("flow".equals(payload.path("targetType").asText())) {
                    if (flowListener != null) flowListener.accept(payload);
                } else handlePickResult(payload);
            }
            case "DOM_SNAPSHOT_FOR_AI" -> handleDomSnapshotForAi(payload);
            case "ACTION_RESULT" -> {
                String action = payload != null ? payload.path("action").asText("") : "";
                boolean ok = payload != null && payload.path("ok").asBoolean(false);
                String detail = payload != null ? payload.path("message").asText("") : "";
                if ("PAGE_FLOW".equals(action) && flowListener != null) flowListener.accept(payload);
                if ("SWITCH_NEXT".equals(action) && msg.getRequestId() != null) {
                    handleSwitchResult(conn, msg.getRequestId(), ok, payload.path("retryable").asBoolean(false));
                }
                emitLog("浏览器执行 [" + action + "] " + (ok ? "成功" : "失败") + (detail.isEmpty() ? "" : ": " + detail));
            }
            case "EVENT_LOG" -> {
                if (payload != null) {
                    emitLog("[扩展] " + payload.path("message").asText(""));
                }
            }
            default -> emitLog("收到未知消息类型: " + type);
        }
    }

    private synchronized void handleStatusReport(WebSocket conn, JsonNode payload) {
        BridgeWebSocketServer server = wsServer;
        if (payload == null || server == null || !server.isPaired(conn)) return;
        try {
            PlaybackStatus status = mapper.treeToValue(payload, PlaybackStatus.class);
            long now = System.currentTimeMillis();
            status.setLastUpdatedEpochMs(now);

            VideoTarget target = new VideoTarget(conn, status);
            boolean changedPage = conn != latestConnection
                    || !Objects.equals(status.getTabId(), latestStatus.getTabId())
                    || !Objects.equals(status.getDocumentId(), latestStatus.getDocumentId())
                    || !Objects.equals(status.getUrl(), latestStatus.getUrl());
            if (changedPage && quizAlertActive) {
                quizAlertActive = false;
                if (quizBannerListener != null) quizBannerListener.accept(null);
            }
            if (!target.equals(lastVideo)) {
                lastVideo = target;
                lastObservedTime = status.getCurrentTime();
                lastProgressAdvanceMs = now;
                if (status.isVideoFound()) {
                    emitLog("检测到当前视频页面: " + safeText(status.getTitle(), status.getHost()));
                }
            }

            AppConfig cfg = configStore.getConfig();
            updateQuizTarget(conn, status, cfg);

            // 1. 优先判断答题弹窗
            if (status.isQuizDetected()) {
                status.setHealthState("QUIZ_BLOCKED");
                if (!quizAlertActive) {
                    quizAlertActive = true;
                    String tip = cfg.isAiQuizEnabled()
                            ? "检测到答题弹窗，已暂停自动切集，AI 将尝试答题并提交。"
                            : "检测到答题弹窗，已暂停自动切集，请切回浏览器完成答题。";
                    if (status.getQuizText() != null && !status.getQuizText().isBlank()) {
                        tip += " 摘要: " + status.getQuizText();
                    }
                    emitLog("⚠ " + tip);
                    if (cfg.isAlertOnQuiz()) {
                        if (cfg.isAlertSoundEnabled()) {
                            alertService.playQuizAlertSound();
                        }
                        if (quizBannerListener != null) {
                            quizBannerListener.accept(tip);
                        }
                    }
                }
            } else {
                if (quizAlertActive) {
                    quizAlertActive = false;
                    emitLog("答题窗口已关闭，恢复正常监控。");
                    if (quizBannerListener != null) {
                        quizBannerListener.accept(null);
                    }
                    if (status.isVideoFound() && status.isPaused() && !status.isEnded()) {
                        sendTargeted(conn, "RESUME_VIDEO", targetPayload(status));
                    }
                }

                // 2. 判断视频是否存在及播放状态
                if (!status.isVideoFound()) {
                    status.setHealthState("NO_VIDEO");
                    maybeTriggerAutoLocateAndPlay(conn, status, cfg, "当前视口未检测到视频，自动上下滚动页面查找...");
                } else if (status.isEnded()) {
                    status.setHealthState("ENDED");
                    if (cfg.isAutoSwitchEnabled()) maybeSwitchNext(target, status, now);
                } else if (status.isPaused()) {
                    status.setHealthState("PAUSED");
                    lastProgressAdvanceMs = now;
                    if (status.getCurrentTime() < 1.5) {
                        maybeTriggerAutoLocateAndPlay(conn, status, cfg, "视频未自动播放，尝试定位并点击播放...");
                    } else if (cfg.isAutoResumeOnUnexpectedPause()) {
                        emitLog("检测到视频暂停，尝试自动恢复播放...");
                        sendTargeted(conn, "RESUME_VIDEO", targetPayload(status));
                    }
                } else {
                    // 处于播放态，检测播放进度是否在正常推进
                    if (Math.abs(status.getCurrentTime() - lastObservedTime) > 0.15) {
                        lastObservedTime = status.getCurrentTime();
                        lastProgressAdvanceMs = now;
                        status.setHealthState("PLAYING");
                    } else if (lastProgressAdvanceMs > 0
                            && (now - lastProgressAdvanceMs) >= cfg.getStallTimeoutSeconds() * 1000L) {
                        status.setHealthState("STALLED");
                        if (now - lastStallAlertMs > STALL_ALERT_COOLDOWN_MS) {
                            lastStallAlertMs = now;
                            emitLog("⚠ 视频画面进度已超过 " + cfg.getStallTimeoutSeconds() + " 秒未推进，疑似网络缓冲卡顿！");
                            if (cfg.isAlertSoundEnabled()) {
                                alertService.playStallAlertSound();
                            }
                        }
                    } else {
                        status.setHealthState("PLAYING");
                    }
                }
            }

            latestConnection = conn;
            latestStatus = status;
            if (statusListener != null) {
                statusListener.accept(status);
            }
        } catch (Exception e) {
            emitLog("处理状态上报出错: " + e.getMessage());
        }
    }

    private void updateQuizTarget(WebSocket conn, PlaybackStatus status, AppConfig config) {
        activeQuizzes.keySet().removeIf(WebSocket::isClosed);
        QuizQuestion question = status.getQuizQuestion();
        if (!config.isAiQuizEnabled() || !status.isQuizDetected() || question == null || !question.isUsable()
                || status.getTabId() == null || status.getUrl() == null
                || status.getDocumentId() == null || status.getQuizDocumentId() == null
                || status.getQuizBindingId() == null || status.getQuizBindingId().isBlank()) {
            activeQuizzes.remove(conn);
            return;
        }
        QuizTarget target = new QuizTarget(conn, status.getTabId(), status.getDocumentId(), status.getUrl(),
                status.getQuizDocumentId(), status.getQuizBindingId(), question.id());
        activeQuizzes.put(conn, target);
        QuizAttempt attempt = quizAttempts.computeIfAbsent(target, ignored -> new QuizAttempt());
        if (quizAttempts.size() > MAX_REMEMBERED_QUIZZES) {
            var entries = quizAttempts.entrySet().iterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                if (!entry.getKey().equals(target) && !entry.getValue().running) {
                    entries.remove();
                    break;
                }
            }
        }
        if (attempt.running || attempt.finished || attempt.count >= MAX_QUIZ_ATTEMPTS
                || (attempt.retryAt != 0 && System.nanoTime() - attempt.retryAt < 0)) return;
        attempt.running = true;
        aiExecutor.execute(() -> answerQuiz(target, question, attempt));
    }

    private void answerQuiz(QuizTarget target, QuizQuestion question, QuizAttempt attempt) {
        try {
            AppConfig config;
            synchronized (this) {
                if (!isCurrentQuiz(target)) return;
                config = configStore.getConfig();
                attempt.count++;
            }
            emitLog("正在请求 AI 判断当前题目的答案...");
            var choices = aiSelectorService.selectQuizAnswers(config, question);
            synchronized (this) {
                if (!isCurrentQuiz(target)) return;
                attempt.finished = true;
                if (choices.isEmpty()) {
                    emitLog("AI 没有给出可提交的答案，请查看答题窗口。");
                    return;
                }
                BridgeWebSocketServer server = wsServer;
                if (server != null) {
                    server.sendTo(target.connection(), "ANSWER_QUIZ", Map.of("tabId", target.tabId(),
                            "documentId", target.documentId(), "url", target.url(),
                            "quizDocumentId", target.quizDocumentId(), "quizId", target.quizId(),
                            "quizBindingId", target.quizBindingId(), "choices", choices), UUID.randomUUID().toString());
                }
            }
        } catch (AiSelectorService.TemporaryApiFailure e) {
            synchronized (this) {
                attempt.finished = attempt.count >= MAX_QUIZ_ATTEMPTS;
                if (!attempt.finished) {
                    long delay = 2L * attempt.count;
                    attempt.retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(delay);
                    emitLog("AI 接口暂时不可用，题目仍有效时将在 " + delay + " 秒后重试。");
                } else {
                    emitLog("AI 答题请求重试次数已用完: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            synchronized (this) {
                attempt.finished = true;
                emitLog("AI 答题失败: " + e.getMessage());
            }
        } finally {
            synchronized (this) {
                attempt.running = false;
            }
        }
    }

    private synchronized void clearQuizBinding(WebSocket conn) {
        activeQuizzes.remove(conn);
    }

    private boolean isCurrentQuiz(QuizTarget target) {
        BridgeWebSocketServer server = wsServer;
        return target.equals(activeQuizzes.get(target.connection())) && configStore.getConfig().isAiQuizEnabled()
                && server != null && server.isPaired(target.connection());
    }

    private void maybeTriggerAutoLocateAndPlay(WebSocket conn, PlaybackStatus status, AppConfig cfg, String reasonLog) {
        if (!cfg.isAutoLocateAndPlay() || status.getTabId() == null) {
            return;
        }
        String key = status.getTabId() + "|" + safeText(status.getDocumentId(), "") + "|"
                + safeText(status.getUrl(), "") + "|" + status.isVideoEntryAllowed();
        if (key.equals(lastAutoLocateKey)) {
            return;
        }
        lastAutoLocateKey = key;
        PageFlow flow = configStore.flowFor(status.getUrl());
        if (flow != null && flow.automatic() && status.getQuizBindingId() != null) {
            emitLog("自动运行网页流程 " + flow.page());
            sendTargeted(conn, "PAGE_FLOW", flowPayload(status, "run", flow));
            return;
        }
        emitLog(reasonLog);
        sendTargeted(conn, "LOCATE_AND_PLAY", targetPayload(status));
    }

    private void maybeSwitchNext(VideoTarget target, PlaybackStatus status, long now) {
        if (target.videoId() == null || target.videoDocumentId() == null
                || target.documentId() == null || target.tabId() == null || target.url() == null
                || status.getVideoFrameId() == null || status.getVideoUrl() == null) return;
        SwitchAttempt attempt = switchAttempts.get(target);
        if (attempt == null) {
            switchAttempts.keySet().removeIf(saved -> saved.connection().isClosed()
                    || (saved.connection() == target.connection() && saved.tabId().equals(target.tabId())));
            if (switchAttempts.size() >= 256) switchAttempts.remove(switchAttempts.keySet().iterator().next());
            attempt = new SwitchAttempt();
            switchAttempts.put(target, attempt);
        }
        long delay = attempt.awaiting ? SWITCH_ACK_TIMEOUT_MS : SWITCH_COOLDOWN_MS;
        if (attempt.finished || attempt.count >= MAX_SWITCH_ATTEMPTS || now - attempt.lastSentAt < delay) return;

        if (dispatchSwitch(target.connection(), status, true, attempt.requestId)) {
            attempt.count++;
            attempt.lastSentAt = now;
            attempt.awaiting = true;
            emitLog("视频已播放完毕，发送切换下一集指令（第 " + attempt.count + " 次）");
        }
    }

    private synchronized void handleSwitchResult(WebSocket conn, String requestId, boolean ok, boolean retryable) {
        for (var entry : switchAttempts.entrySet()) {
            SwitchAttempt attempt = entry.getValue();
            if (entry.getKey().connection() == conn && attempt.requestId.equals(requestId)) {
                attempt.awaiting = false;
                attempt.finished |= ok || !retryable;
                return;
            }
        }
    }

    private void handlePickResult(JsonNode payload) {
        if (payload == null) {
            return;
        }
        String host = payload.path("host").asText("").trim();
        String targetType = payload.path("targetType").asText("").trim();
        String selector = payload.path("selector").asText("").trim();

        if (host.isEmpty() || selector.isEmpty()) {
            emitLog("点选结果无效，未保存。");
            return;
        }

        synchronized (configStore) {
            SiteRule rule = configStore.getRule(host).orElseGet(() -> new SiteRule(host));
            switch (targetType) {
                case "video" -> rule.setVideoSelector(selector);
                case "catalog" -> rule.setCatalogItemSelector(selector);
                case "activeItem" -> rule.setActiveItemSelector(selector);
                case "nextButton" -> rule.setNextButtonSelector(selector);
                case "videoEntry" -> rule.setVideoEntrySelector(selector);
                case "quizModal" -> rule.setQuizModalSelector(selector);
                default -> {
                    emitLog("未知的点选目标类型: " + targetType);
                    return;
                }
            }
            rule.setSource("manual");
            configStore.saveOrUpdateRule(rule);
        }
        emitLog("已保存 [" + host + "] 的 " + targetType + " 选择器: " + selector);
        pushAllRulesToExtension();
        if (rulesChangedListener != null) {
            rulesChangedListener.run();
        }
    }

    private void handleDomSnapshotForAi(JsonNode payload) {
        if (payload == null) {
            return;
        }
        AppConfig cfg = configStore.getConfig();
        if (!cfg.isAiEnabled()) {
            emitLog("未启用 AI 识别兜底，请先在「AI API 设置」中开启并填写 API Key。");
            return;
        }
        String host = payload.path("host").asText("");
        String url = payload.path("url").asText("");
        String domSummary = payload.path("domSummary").asText("");
        if (host.isBlank() || domSummary.isBlank()) {
            emitLog("页面 DOM 摘要为空，无法调用 AI 识别。");
            return;
        }

        emitLog("正在调用 AI API (" + cfg.getAiModel() + ") 分析 [" + host + "] 页面结构...");
        aiExecutor.submit(() -> {
            try {
                SiteRule aiRule = aiSelectorService.identifySelectors(cfg, host, url, domSummary);
                configStore.mergeAiRule(aiRule);
                pushAllRulesToExtension();
                if (rulesChangedListener != null) {
                    rulesChangedListener.run();
                }
                emitLog("AI 识别完成并已缓存 [" + host + "] 的站点规则，后续访问无需再调用 AI。");
            } catch (Exception e) {
                emitLog("AI 识别失败: " + e.getMessage());
            }
        });
    }

    // ---- 下发给浏览器扩展的控制指令 ----

    public void pushAllRulesToExtension() {
        BridgeWebSocketServer server = wsServer;
        if (server != null) server.broadcastCommand("SYNC_RULES", Map.of("rules", configStore.getAllRules()));
    }

    public synchronized void sendSwitchNext() {
        if (latestStatus.getDocumentId() == null || latestStatus.getTabId() == null
                || !isLatestConnectionPaired()) {
            emitLog("尚未收到已配对课程页面的状态，无法切换下一集。");
            return;
        }
        SwitchAttempt attempt = switchAttempts.get(new VideoTarget(latestConnection, latestStatus));
        String requestId = attempt != null && !attempt.finished
                ? attempt.requestId : UUID.randomUUID().toString();
        dispatchSwitch(latestConnection, latestStatus, false, requestId);
    }

    private boolean dispatchSwitch(WebSocket conn, PlaybackStatus status, boolean automatic, String requestId) {
        Map<String, Object> target = targetPayload(status);
        target.put("automatic", automatic);
        target.put("currentCatalogIndex", status.getCurrentCatalogIndex());
        BridgeWebSocketServer server = wsServer;
        return server != null && server.sendTo(conn, "SWITCH_NEXT", target, requestId);
    }

    private Map<String, Object> targetPayload(PlaybackStatus status) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("tabId", status.getTabId());
        payload.put("documentId", status.getDocumentId());
        payload.put("url", status.getUrl());
        payload.put("videoFrameId", status.getVideoFrameId());
        payload.put("videoDocumentId", status.getVideoDocumentId());
        payload.put("videoUrl", status.getVideoUrl());
        payload.put("videoId", status.getVideoId());
        return payload;
    }

    private boolean sendTargeted(WebSocket connection, String type, Map<String, Object> payload) {
        BridgeWebSocketServer server = wsServer;
        return server != null && server.sendTo(connection, type, payload, null);
    }

    private boolean isLatestConnectionPaired() {
        BridgeWebSocketServer server = wsServer;
        return server != null && server.isPaired(latestConnection);
    }

    private synchronized boolean sendUserCommand(String type, Map<String, Object> options) {
        BridgeWebSocketServer server = wsServer;
        if (server == null) return false;
        if (isLatestConnectionPaired()) {
            Map<String, Object> target = targetPayload(latestStatus);
            target.putAll(options);
            return server.sendTo(latestConnection, type, target, null);
        }
        return server.sendTo(server.getSinglePairedClient(), type, options, null);
    }

    public void sendResumeVideo() {
        if (!sendUserCommand("RESUME_VIDEO", Map.of())) emitLog("无法确定已配对的浏览器，未恢复播放。");
    }

    public void sendLocateAndPlay() {
        if (sendUserCommand("LOCATE_AND_PLAY", Map.of("userInitiated", true))) {
            emitLog("已通知浏览器上下查找视频并点击播放...");
        } else {
            emitLog("无法确定已配对的浏览器，未执行查找播放。");
        }
    }

    private Map<String, Object> flowPayload(PlaybackStatus status, String operation, PageFlow flow) {
        var target = targetPayload(status);
        target.put("operation", operation);
        target.put("quizBindingId", status.getQuizBindingId());
        target.put("flow", flow);
        return target;
    }

    public synchronized boolean sendFlow(String operation, String page, PageFlow flow) {
        if (!isLatestConnectionPaired() || latestStatus.getQuizBindingId() == null) return false;
        if (!operation.equals("stop") && !PageFlow.scope(latestStatus.getUrl()).equals(page)) return false;
        return sendTargeted(latestConnection, "PAGE_FLOW", flowPayload(latestStatus, operation, flow));
    }

    public void sendStartPick(String targetType) {
        if (sendUserCommand("START_PICK", Map.of("targetType", targetType))) {
            emitLog("已开启网页点选模式 [" + targetType + "]，请切到浏览器点击对应区域（按 ESC 可取消）。");
        } else {
            emitLog("无法确定已配对的浏览器，未开启点选模式。");
        }
    }

    public void sendRequestAiSnapshot() {
        if (!configStore.getConfig().isAiEnabled()) {
            emitLog("请先在「AI API 设置」标签页中勾选启用 AI 兜底并保存配置。");
            return;
        }
        if (sendUserCommand("REQUEST_DOM_SNAPSHOT", Map.of())) {
            emitLog("正在向浏览器请求当前页面的精简 DOM 结构...");
        } else {
            emitLog("无法确定已配对的浏览器，未请求页面结构。");
        }
    }

    private String safeText(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) return primary;
        return fallback != null ? fallback : "未知页面";
    }

    private void emitLog(String msg) {
        if (logListener != null) {
            logListener.accept(msg);
        }
    }
}
