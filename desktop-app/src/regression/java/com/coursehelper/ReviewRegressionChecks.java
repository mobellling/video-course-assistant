package com.coursehelper;

import com.coursehelper.config.ConfigStore;
import com.coursehelper.model.AppConfig;
import com.coursehelper.model.PlaybackStatus;
import com.coursehelper.model.QuizQuestion;
import com.coursehelper.model.SiteRule;
import com.coursehelper.model.PageFlow;
import com.coursehelper.service.HtmlButtons;
import com.coursehelper.service.AiSelectorService;
import com.coursehelper.service.AlertService;
import com.coursehelper.service.PlaybackMonitorService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.ServerSocket;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

public class ReviewRegressionChecks {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String EXTENSION_ORIGIN = "chrome-extension://abcdefghijklmnopabcdefghijklmnop";
    private static final String CLIENT_NONCE = "34".repeat(32);

    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("coursehelper-checks-");
        String originalHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            ConfigStore store = checkConfigAndRules();
            checkFlow(store, home);
            checkQuizModelResponse();
            checkQuizConnectionsAndRetry(store);
            checkBridgeAndSwitching(store);
        } finally {
            System.setProperty("user.home", originalHome);
            try (var files = Files.walk(home)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }

    private static void checkQuizConnectionsAndRetry(ConfigStore store) throws Exception {
        var calls = new AtomicInteger();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var transientFailure = new CountDownLatch(1);
        var api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        api.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                int call = calls.incrementAndGet();
                if (call == 1) {
                    started.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Quiz API never released");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                } else if (call == 2) {
                    exchange.sendResponseHeaders(503, -1);
                    transientFailure.countDown();
                    return;
                }
                byte[] body = JSON.writeValueAsBytes(Map.of("choices", List.of(
                        Map.of("message", Map.of("content", "{\"choices\":[2]}")))));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        api.start();
        int port;
        try (ServerSocket available = new ServerSocket(0)) {
            port = available.getLocalPort();
        }
        var config = store.getConfig();
        config.setWsPort(port);
        config.setAiQuizEnabled(true);
        config.setAlertOnQuiz(false);
        config.setAutoLocateAndPlay(false);
        config.setAiBaseUrl("http://127.0.0.1:" + api.getAddress().getPort() + "/v1");
        config.setAiApiKey("local-test");
        var monitor = new PlaybackMonitorService(store, new AlertService(), new AiSelectorService());
        var listening = new CompletableFuture<Void>();
        var states = new LinkedBlockingQueue<PlaybackStatus>();
        monitor.setLogListener(log -> {
            if (log.contains("ws://127.0.0.1:" + port)) listening.complete(null);
        });
        monitor.setStatusListener(states::add);
        monitor.startServer();
        try {
            listening.get(5, TimeUnit.SECONDS);
            try (Client first = new Client(port, EXTENSION_ORIGIN);
                 Client second = new Client(port, EXTENSION_ORIGIN)) {
                first.pair(store.getPairingKey());
                second.pair(store.getPairingKey());
                var quiz = new HashMap<>(status(11, false));
                quiz.put("quizDetected", true);
                quiz.put("quizDocumentId", "quiz-frame");
                quiz.put("quizQuestion", new QuizQuestion("first", "2 + 2 = ?", false, List.of("3", "4")));
                first.send("STATUS_REPORT", quiz, null);
                check(states.poll(5, TimeUnit.SECONDS) != null, "Unbound status did not reach monitor");
                check(!started.await(300, TimeUnit.MILLISECONDS), "A quiz without a manual binding reached the API");

                quiz.put("quizBindingId", "manual-binding");
                first.send("STATUS_REPORT", quiz, null);
                check(started.await(5, TimeUnit.SECONDS), "Bound quiz did not reach the API");
                check(states.poll(5, TimeUnit.SECONDS).getTabId() == 11, "First quiz status missing");
                second.send("STATUS_REPORT", status(22, false), null);
                check(states.poll(5, TimeUnit.SECONDS).getTabId() == 22, "Other client's status not received");
                release.countDown();
                JsonNode answer = first.take("ANSWER_QUIZ");
                check(answer.path("payload").path("quizId").asText().equals("first")
                        && answer.path("payload").path("quizBindingId").asText().equals("manual-binding"),
                        "Unrelated status broke the original answer or stripped the binding");
                check(second.messages.stream().noneMatch(message -> "ANSWER_QUIZ".equals(message.path("type").asText())),
                        "Answer was sent to the other browser");

                quiz.put("quizQuestion", new QuizQuestion("retry", "1 + 3 = ?", false, List.of("3", "4")));
                first.send("STATUS_REPORT", quiz, null);
                check(transientFailure.await(5, TimeUnit.SECONDS), "Retry fixture did not return 503");
                first.send("STATUS_REPORT", quiz, null);
                check(calls.get() == 2, "Quiz retried before the backoff");
                Thread.sleep(2200);
                first.send("STATUS_REPORT", quiz, null);
                JsonNode retried = first.take("ANSWER_QUIZ");
                check(retried.path("payload").path("quizId").asText().equals("retry") && calls.get() == 3,
                        "Transient failure did not trigger one fresh model request");
                first.send("ACTION_RESULT", Map.of("action", "ANSWER_QUIZ", "ok", false), retried.path("requestId").asText());
                first.send("STATUS_REPORT", quiz, null);
                Thread.sleep(300);
                check(calls.get() == 3 && first.messages.stream()
                        .noneMatch(message -> "ANSWER_QUIZ".equals(message.path("type").asText())),
                        "Browser action failure triggered a duplicate AI request or submission");
            }
            System.out.println("PASS manual quiz binding, isolated browser connections and transient quiz-model retry");
        } finally {
            release.countDown();
            monitor.shutdown();
            api.stop(0);
        }
    }

    private static void checkQuizModelResponse() throws Exception {
        var api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var reply = new AtomicReference<>("{\"choices\":[2]}");
        var prompt = new AtomicReference<JsonNode>();
        api.createContext("/v1/chat/completions", exchange -> {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            prompt.set(JSON.readTree(request.path("messages").get(1).path("content").asText()));
            byte[] bytes = JSON.writeValueAsBytes(Map.of("choices", List.of(Map.of("message",
                    Map.of("content", reply.get())))));
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        api.start();
        try {
            var config = new AppConfig();
            config.setAiBaseUrl("http://127.0.0.1:" + api.getAddress().getPort() + "/v1");
            config.setAiApiKey("local-test");
            var service = new AiSelectorService();
            var question = new QuizQuestion("local-question", "2 + 2 = ?", false, List.of("3", "4"));
            check(service.selectQuizAnswers(config, question).equals(List.of(2)), "Valid choice was rejected");
            check(prompt.get().size() == 3 && prompt.get().path("question").asText().equals(question.question())
                    && prompt.get().path("options").size() == 2, "Quiz API prompt contains unexpected fields");
            reply.set("{\"choices\":[]}");
            check(service.selectQuizAnswers(config, question).isEmpty(), "Abstention was not preserved");
            for (String invalid : List.of("{\"choices\":[1,2]}", "{\"choices\":[3]}", "{\"choices\":[\"2\"]}")) {
                reply.set(invalid);
                try {
                    service.selectQuizAnswers(config, question);
                    throw new AssertionError("Accepted invalid model output");
                } catch (IllegalArgumentException expected) {
                    // Invalid model output must stop before any browser action.
                }
            }
            System.out.println("PASS quiz API payload, answer validation, and abstention");
        } finally {
            api.stop(0);
        }
    }

    private static void checkFlow(ConfigStore store, Path home) throws Exception {
        Path html = home.resolve("page.html");
        Files.writeString(html, "<script>throw 1</script><li role='option' id='dct2'>2视频</li>"
                + "<button>展开</button><form><button>提交</button></form>");
        var candidates = HtmlButtons.read(html.toFile());
        check(candidates.size() == 2 && candidates.getFirst().target().equals("#dct2"), "HTML buttons");
        var flow = new PageFlow("https://COURSE.test:443/study?secret=abc#x", true, true,
                List.of(candidates.getFirst(), new PageFlow.Step("wait","1000",""),
                        new PageFlow.Step("point","25.2,45","播放")));
        store.updateFlow(flow.page(), flow);
        check(flow.equals(new ConfigStore().flowFor("https://course.test/study?chapter=2")), "flow persistence");
        check(store.flowFor("http://course.test/study") == null && store.flowFor("https://course.test/other") == null, "flow scope");
        check(!Files.readString(store.getDataDir().resolve("flows.json")).contains("secret"), "URL query leaked");
        store.updateFlow(flow.page(), null);
        check(new ConfigStore().flowPages().isEmpty(), "flow deletion");
    }

    private static ConfigStore checkConfigAndRules() throws Exception {
        ConfigStore store = new ConfigStore();
        var config = store.getConfig();
        config.setWsPort(21345);
        store.saveConfig();
        Files.writeString(store.getDataDir().resolve("rules.json"), "[");
        ConfigStore reopened = new ConfigStore();
        check(reopened.getConfig().getWsPort() == 21345, "Damaged rules changed the saved port");
        check(reopened.getPairingKey().equals(store.getPairingKey()), "Pairing key changed after restart");

        SiteRule manual = new SiteRule("course.test");
        manual.setNextButtonSelector("#manual");
        reopened.saveOrUpdateRule(manual);
        SiteRule proposal = new SiteRule("course.test");
        proposal.setSource("ai");
        proposal.setNextButtonSelector("#ai");
        proposal.setQuizModalSelector("#quiz");
        reopened.mergeAiRule(proposal);
        SiteRule saved = new ConfigStore().getRule("course.test").orElseThrow();
        check("#manual".equals(saved.getNextButtonSelector())
                && "#quiz".equals(saved.getQuizModalSelector())
                && "manual".equals(saved.getSource()), "AI merge did not preserve manual data or fill the gap");
        System.out.println("PASS config isolation, persistent pairing key and AI/manual merge");
        return reopened;
    }

    private static void checkBridgeAndSwitching(ConfigStore store) throws Exception {
        int port;
        try (ServerSocket available = new ServerSocket(0)) {
            port = available.getLocalPort();
        }
        store.getConfig().setWsPort(port);
        store.getConfig().setAutoSwitchEnabled(true);
        store.getConfig().setAutoResumeOnUnexpectedPause(false);
        var monitor = new PlaybackMonitorService(store, new AlertService(), new AiSelectorService());
        var listening = new CompletableFuture<Void>();
        var states = new LinkedBlockingQueue<PlaybackStatus>();
        monitor.setLogListener(log -> {
            if (log.contains("ws://127.0.0.1:" + port)) listening.complete(null);
        });
        monitor.setStatusListener(states::add);
        monitor.startServer();
        try {
            listening.get(5, TimeUnit.SECONDS);
            checkRejectedOrigin(port);
            try (Client wrongKey = new Client(port, EXTENSION_ORIGIN)) {
                String nonce = wrongKey.take("AUTH_CHALLENGE").path("payload").path("nonce").asText();
                wrongKey.send("AUTH_RESPONSE", Map.of("nonce", CLIENT_NONCE,
                        "proof", sign("13".repeat(32), "extension", nonce)), null);
                check(wrongKey.closed.get(5, TimeUnit.SECONDS) == 1008, "Incorrect pairing key was accepted");
            }
            try (Client unpaired = new Client(port, EXTENSION_ORIGIN)) {
                unpaired.take("AUTH_CHALLENGE");
                check(unpaired.messages.poll(250, TimeUnit.MILLISECONDS) == null, "Rules sent before authentication");
            }

            try (Client first = new Client(port, EXTENSION_ORIGIN);
                 Client second = new Client(port, EXTENSION_ORIGIN)) {
                first.pair(store.getPairingKey());
                second.pair(store.getPairingKey());
                first.send("STATUS_REPORT", status(11, false), null);
                PlaybackStatus paused = states.poll(5, TimeUnit.SECONDS);
                check(paused != null && "PAUSED".equals(paused.getHealthState()), "Tail pause was treated as ended");
                check(first.messages.stream().noneMatch(ReviewRegressionChecks::isSwitch), "Tail pause dispatched a switch");

                first.send("STATUS_REPORT", status(11, true), null);
                JsonNode request = first.take("SWITCH_NEXT");
                String requestId = request.path("requestId").asText();
                check(!requestId.isBlank() && request.path("payload").path("tabId").asInt() == 11
                        && "page-11".equals(request.path("payload").path("documentId").asText()),
                        "Switch did not bind the originating tab and document");
                check(second.messages.stream().noneMatch(ReviewRegressionChecks::isSwitch), "Switch was broadcast");

                first.send("ACTION_RESULT", Map.of("action", "SWITCH_NEXT", "ok", false, "retryable", true), requestId);
                Thread.sleep(6100);
                first.send("STATUS_REPORT", status(11, true), null);
                JsonNode retry = first.take("SWITCH_NEXT");
                check(requestId.equals(retry.path("requestId").asText()), "Retry did not preserve request identity");
                first.send("ACTION_RESULT", Map.of("action", "SWITCH_NEXT", "ok", true), requestId);
                Thread.sleep(6100);
                first.send("STATUS_REPORT", status(11, true), null);
                check(first.messages.poll(300, TimeUnit.MILLISECONDS) == null, "Success was followed by another switch");
                store.getConfig().setAutoLocateAndPlay(true);
                String page = "https://course.test/study";
                store.updateFlow(page, new PageFlow(page, true, true, List.of(
                        new PageFlow.Step("click", "#dct2", "2视频"), new PageFlow.Step("wait", "500", ""))));
                for (int chapter = 1; chapter <= 2; chapter++) {
                    var report = new HashMap<>(status(11, false));
                    report.put("url", page + "?chapter=" + chapter);
                    report.put("videoFound", false);
                    report.put("quizBindingId", "bound");
                    report.put("videoEntryAllowed", true);
                    first.send("STATUS_REPORT", report, null);
                    first.send("STATUS_REPORT", report, null);
                    var payload = first.take("PAGE_FLOW").path("payload");
                    check(payload.path("url").asText().equals(report.get("url"))
                            && payload.path("quizBindingId").asText().equals("bound")
                            && payload.at("/flow/steps/0/target").asText().equals("#dct2"), "Incorrect workflow dispatch");
                }
                check(first.messages.poll(300, TimeUnit.MILLISECONDS) == null, "Duplicate workflow");
                System.out.println("PASS bound workflow dispatch across two chapters and repeated reports");
            }
            System.out.println("PASS origin and pairing checks, authenticated unicast, tail pause, and correlated retry");
        } finally {
            monitor.shutdown();
        }
    }

    private static boolean isSwitch(JsonNode message) {
        return "SWITCH_NEXT".equals(message.path("type").asText());
    }

    private static Map<String, Object> status(int tab, boolean ended) {
        String page = "page-" + tab;
        String url = "https://course.test/" + tab;
        return Map.ofEntries(Map.entry("tabId", tab), Map.entry("documentId", page), Map.entry("url", url),
                Map.entry("videoFrameId", 0), Map.entry("videoDocumentId", page), Map.entry("videoUrl", url),
                Map.entry("videoId", "video-" + tab), Map.entry("videoFound", true), Map.entry("paused", true),
                Map.entry("ended", ended), Map.entry("currentTime", ended ? 60 : 59), Map.entry("duration", 60));
    }

    private static void checkRejectedOrigin(int port) throws Exception {
        try (Client ignored = new Client(port, "https://example.test")) {
            throw new AssertionError("Web origin was accepted");
        } catch (java.util.concurrent.ExecutionException e) {
            check(e.getCause() instanceof java.net.http.WebSocketHandshakeException, "Unexpected rejection: " + e);
        }
    }

    private static String sign(String key, String role, String nonce) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HexFormat.of().parseHex(key), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((role + ":" + nonce + ":" + CLIENT_NONCE)
                .getBytes(StandardCharsets.US_ASCII)));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static class Client implements WebSocket.Listener, AutoCloseable {
        final BlockingQueue<JsonNode> messages = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        final StringBuilder incoming = new StringBuilder();
        final HttpClient http = HttpClient.newHttpClient();
        final WebSocket socket;

        Client(int port, String origin) throws Exception {
            try {
                socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(3)).header("Origin", origin)
                        .buildAsync(URI.create("ws://127.0.0.1:" + port), this).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                http.close();
                throw e;
            }
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            incoming.append(data);
            if (last) {
                try {
                    messages.add(JSON.readTree(incoming.toString()));
                } catch (Exception e) {
                    closed.completeExceptionally(e);
                } finally {
                    incoming.setLength(0);
                }
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            closed.complete(statusCode);
            return null;
        }

        void pair(String key) throws Exception {
            String nonce = take("AUTH_CHALLENGE").path("payload").path("nonce").asText();
            send("AUTH_RESPONSE", Map.of("nonce", CLIENT_NONCE, "proof", sign(key, "extension", nonce)), null);
            String proof = take("AUTH_OK").path("payload").path("proof").asText();
            check(proof.equals(sign(key, "desktop", nonce)), "Desktop proof did not match");
            take("SYNC_RULES");
        }

        JsonNode take(String type) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (deadline > System.nanoTime()) {
                JsonNode message = messages.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (message != null && type.equals(message.path("type").asText())) return message;
            }
            throw new AssertionError("No message received for " + type);
        }

        void send(String type, Map<String, ?> payload, String requestId) throws Exception {
            var message = JSON.createObjectNode().put("type", type);
            message.set("payload", JSON.valueToTree(payload));
            if (requestId != null) message.put("requestId", requestId);
            socket.sendText(JSON.writeValueAsString(message), true).get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            socket.abort();
            http.close();
        }
    }
}
