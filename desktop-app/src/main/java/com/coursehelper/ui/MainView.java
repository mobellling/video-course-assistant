package com.coursehelper.ui;

import com.coursehelper.config.ConfigStore;
import com.coursehelper.model.AppConfig;
import com.coursehelper.model.PlaybackStatus;
import com.coursehelper.model.SiteRule;
import com.coursehelper.service.AiSelectorService;
import com.coursehelper.service.PlaybackMonitorService;
import javafx.application.Platform;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Parent;
import javafx.scene.control.*;
import javafx.animation.PauseTransition;
import javafx.util.Duration;
import javafx.scene.layout.*;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/**
 * JavaFX 主界面：使用引导、实时监控、站点规则与设置。
 */
public class MainView {
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final ConfigStore configStore;
    private final PlaybackMonitorService monitorService;
    private final AiSelectorService aiSelectorService;

    private SetupGuide guide;
    private boolean connected;
    private boolean videoFound;
    private final PauseTransition staleReport = new PauseTransition(Duration.seconds(12));
    private final BorderPane root = new BorderPane();

    // 顶部状态栏控件
    private final Label connBadge = new Label("● 等待浏览器插件连接");
    private final Label wsPortLabel = new Label();
    private final CheckBox autoSwitchToggle = new CheckBox("播完自动切换下一集");
    private final CheckBox quizAlertToggle = new CheckBox("答题弹窗提醒");

    // 答题弹窗醒目横幅
    private final HBox quizBanner = new HBox(10);
    private final Label quizBannerLabel = new Label();

    // 实时监控卡片控件
    private final Label pageTitleLabel = new Label("尚未检测到视频页面");
    private final Label pageHostLabel = new Label("请在 Chrome / Edge 中打开课程视频页并确保插件已启用");
    private final Label healthBadge = new Label("待机中");
    private final ProgressBar videoProgressBar = new ProgressBar(0);
    private final Label timeLabel = new Label("00:00 / 00:00");
    private final Label catalogLabel = new Label("目录状态：未识别");
    private final Label nextBtnLabel = new Label("下一集按钮：未识别");
    private final TextArea logArea = new TextArea();

    // 站点规则表
    private final ObservableList<SiteRule> ruleItems = FXCollections.observableArrayList();
    private final TableView<SiteRule> ruleTable = new TableView<>(ruleItems);

    public MainView(ConfigStore configStore, PlaybackMonitorService monitorService, AiSelectorService aiSelectorService) {
        this.configStore = configStore;
        this.monitorService = monitorService;
        this.aiSelectorService = aiSelectorService;

        buildLayout();
        bindServiceCallbacks();
        refreshRulesTable();
    }

    public Parent getRoot() {
        return root;
    }

    private void buildLayout() {
        root.getStyleClass().add("app-root");

        // 1. 顶部栏
        root.setTop(buildTopBar());

        // 2. 中间标签页
        TabPane tabPane = new TabPane();
        tabPane.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);

        Tab monitorTab = new Tab("实时监控", buildMonitorTab());
        Tab rulesTab = new Tab("站点规则", buildRulesTab());
        Tab settingsTab = new Tab("AI API 与设置", buildSettingsTab());

        guide = new SetupGuide(configStore, () -> tabPane.getSelectionModel().select(monitorTab));
        Tab flows = new Tab("网页流程", new FlowEditor(configStore, monitorService));
        tabPane.getTabs().addAll(new Tab("使用引导", guide), monitorTab, flows, rulesTab, settingsTab);
        root.setCenter(tabPane);
    }

    private VBox buildTopBar() {
        AppConfig cfg = configStore.getConfig();

        connBadge.getStyleClass().addAll("badge", "badge-offline");
        wsPortLabel.setText("本地服务: ws://127.0.0.1:" + cfg.getWsPort());
        wsPortLabel.getStyleClass().add("muted-text");

        autoSwitchToggle.setSelected(cfg.isAutoSwitchEnabled());
        autoSwitchToggle.selectedProperty().addListener((obs, oldV, newV) -> {
            configStore.getConfig().setAutoSwitchEnabled(newV);
            configStore.saveConfig();
            appendLog("自动切换下一集已" + (newV ? "开启" : "关闭"));
        });

        quizAlertToggle.setSelected(cfg.isAlertOnQuiz());
        quizAlertToggle.selectedProperty().addListener((obs, oldV, newV) -> {
            configStore.getConfig().setAlertOnQuiz(newV);
            configStore.saveConfig();
        });

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox bar = new HBox(14, connBadge, wsPortLabel, spacer, autoSwitchToggle, quizAlertToggle);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(12, 16, 12, 16));
        bar.getStyleClass().add("top-bar");

        // 答题弹窗提醒横幅（默认隐藏）
        quizBanner.setAlignment(Pos.CENTER_LEFT);
        quizBanner.setPadding(new Insets(10, 16, 10, 16));
        quizBanner.getStyleClass().add("quiz-banner");
        quizBannerLabel.getStyleClass().add("quiz-banner-text");
        quizBannerLabel.setWrapText(true);
        HBox.setHgrow(quizBannerLabel, Priority.ALWAYS);
        Button dismissBtn = new Button("我知道了");
        dismissBtn.setOnAction(e -> setQuizBanner(null));
        quizBanner.getChildren().addAll(quizBannerLabel, dismissBtn);
        quizBanner.setVisible(false);
        quizBanner.setManaged(false);

        return new VBox(bar, quizBanner);
    }

    private VBox buildMonitorTab() {
        VBox container = new VBox(14);
        container.setPadding(new Insets(16));

        // 卡片 1: 当前视频状态
        VBox statusCard = new VBox(10);
        statusCard.getStyleClass().add("card");

        pageTitleLabel.getStyleClass().add("card-title");
        pageHostLabel.getStyleClass().add("muted-text");
        healthBadge.getStyleClass().addAll("badge", "badge-idle");

        VBox titleBox = new VBox(3, pageTitleLabel, pageHostLabel);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox headerRow = new HBox(12, titleBox, spacer, healthBadge);
        headerRow.setAlignment(Pos.CENTER_LEFT);

        videoProgressBar.setMaxWidth(Double.MAX_VALUE);
        videoProgressBar.setPrefHeight(10);
        HBox.setHgrow(videoProgressBar, Priority.ALWAYS);
        HBox progressRow = new HBox(12, videoProgressBar, timeLabel);
        progressRow.setAlignment(Pos.CENTER_LEFT);

        HBox metaRow = new HBox(24, catalogLabel, nextBtnLabel);
        metaRow.getStyleClass().add("muted-text");

        statusCard.getChildren().addAll(headerRow, progressRow, metaRow);

        // 卡片 2: 快捷联动操作
        VBox actionCard = new VBox(10);
        actionCard.getStyleClass().add("card");
        Label actionTitle = new Label("浏览器联动与页面元素识别");
        actionTitle.getStyleClass().add("section-title");

        Button nextBtn = new Button("手动切下一集");
        nextBtn.getStyleClass().add("btn-primary");
        nextBtn.setOnAction(e -> monitorService.sendSwitchNext());

        Button resumeBtn = new Button("恢复播放");
        resumeBtn.setOnAction(e -> monitorService.sendResumeVideo());

        Button locatePlayBtn = new Button("查找并播放视频");
        locatePlayBtn.setTooltip(new Tooltip("上下滚动页面查找底端或懒加载视频，定位后自动点击播放"));
        locatePlayBtn.setOnAction(e -> monitorService.sendLocateAndPlay());

        Button pickCatalogBtn = new Button("点选目录项");
        pickCatalogBtn.setTooltip(new Tooltip("在网页中点击一次课程目录里的任意一节，自动记住该网站的目录规则"));
        pickCatalogBtn.setOnAction(e -> monitorService.sendStartPick("catalog"));

        Button pickNextBtn = new Button("点选下一集按钮");
        pickNextBtn.setTooltip(new Tooltip("在网页中点击一次“下一节/下一集”按钮，自动记住选择器"));
        pickNextBtn.setOnAction(e -> monitorService.sendStartPick("nextButton"));

        Button pickVideoEntryBtn = new Button("点选视频入口");
        pickVideoEntryBtn.setTooltip(new Tooltip("记住当前站点用于打开视频的页签或按钮"));
        pickVideoEntryBtn.setOnAction(e -> monitorService.sendStartPick("videoEntry"));

        Button pickQuizBtn = new Button("点选答题弹窗");
        pickQuizBtn.setTooltip(new Tooltip("答题弹窗出现时，点击弹窗区域以记住该网站的弹窗选择器"));
        pickQuizBtn.setOnAction(e -> monitorService.sendStartPick("quizModal"));

        Button aiDetectBtn = new Button("AI 兜底识别当前页");
        aiDetectBtn.getStyleClass().add("btn-accent");
        aiDetectBtn.setTooltip(new Tooltip("纯规则识别不到时，调用 AI API 分析一次页面结构并缓存规则"));
        aiDetectBtn.setOnAction(e -> monitorService.sendRequestAiSnapshot());

        FlowPane btnFlow = new FlowPane(10, 10, nextBtn, resumeBtn, locatePlayBtn, pickVideoEntryBtn,
                pickCatalogBtn, pickNextBtn, pickQuizBtn, aiDetectBtn);
        actionCard.getChildren().addAll(actionTitle, btnFlow);

        // 卡片 3: 实时日志
        VBox logCard = new VBox(8);
        logCard.getStyleClass().add("card");
        VBox.setVgrow(logCard, Priority.ALWAYS);

        Label logTitle = new Label("运行日志");
        logTitle.getStyleClass().add("section-title");
        Region logSpacer = new Region();
        HBox.setHgrow(logSpacer, Priority.ALWAYS);
        Button clearLogBtn = new Button("清空日志");
        clearLogBtn.setOnAction(e -> logArea.clear());
        HBox logHeader = new HBox(10, logTitle, logSpacer, clearLogBtn);
        logHeader.setAlignment(Pos.CENTER_LEFT);

        logArea.setEditable(false);
        logArea.setWrapText(true);
        logArea.getStyleClass().add("log-area");
        VBox.setVgrow(logArea, Priority.ALWAYS);

        logCard.getChildren().addAll(logHeader, logArea);

        container.getChildren().addAll(statusCard, actionCard, logCard);
        return container;
    }

    private VBox buildRulesTab() {
        VBox container = new VBox(12);
        container.setPadding(new Insets(16));

        Label tip = new Label("这里保存着每个域名通过「网页点选」或「AI 兜底识别」记下来的 CSS 选择器，下次打开对应网站会自动生效，无需重复配置。");
        tip.getStyleClass().add("muted-text");
        tip.setWrapText(true);

        TableColumn<SiteRule, String> hostCol = new TableColumn<>("域名 (Host)");
        hostCol.setCellValueFactory(c -> new SimpleStringProperty(nullToDash(c.getValue().getHost())));
        hostCol.setPrefWidth(170);

        TableColumn<SiteRule, String> catalogCol = new TableColumn<>("目录项选择器");
        catalogCol.setCellValueFactory(c -> new SimpleStringProperty(nullToDash(c.getValue().getCatalogItemSelector())));
        catalogCol.setPrefWidth(200);

        TableColumn<SiteRule, String> nextCol = new TableColumn<>("下一集按钮选择器");
        nextCol.setCellValueFactory(c -> new SimpleStringProperty(nullToDash(c.getValue().getNextButtonSelector())));
        nextCol.setPrefWidth(180);

        TableColumn<SiteRule, String> quizCol = new TableColumn<>("答题弹窗选择器");
        quizCol.setCellValueFactory(c -> new SimpleStringProperty(nullToDash(c.getValue().getQuizModalSelector())));
        quizCol.setPrefWidth(170);

        TableColumn<SiteRule, String> srcCol = new TableColumn<>("来源");
        srcCol.setCellValueFactory(c -> new SimpleStringProperty(nullToDash(c.getValue().getSource())));
        srcCol.setPrefWidth(80);

        TableColumn<SiteRule, String> timeCol = new TableColumn<>("更新时间");
        timeCol.setCellValueFactory(c -> new SimpleStringProperty(nullToDash(c.getValue().getUpdatedAt())));
        timeCol.setPrefWidth(140);

        ruleTable.getColumns().setAll(java.util.List.of(hostCol, catalogCol, nextCol, quizCol, srcCol, timeCol));
        ruleTable.setPlaceholder(new Label("暂无已保存的站点规则。纯启发式规则已默认生效，遇到无法识别的网站可使用「点选」或「AI 兜底识别」。"));
        VBox.setVgrow(ruleTable, Priority.ALWAYS);

        Button addBtn = new Button("手动新增/编辑规则");
        addBtn.setOnAction(e -> showRuleEditorDialog(ruleTable.getSelectionModel().getSelectedItem()));

        Button syncBtn = new Button("同步到浏览器");
        syncBtn.setOnAction(e -> {
            monitorService.pushAllRulesToExtension();
            appendLog("已手动向浏览器插件同步全部站点规则。");
        });

        Button deleteBtn = new Button("删除选中规则");
        deleteBtn.setOnAction(e -> {
            SiteRule selected = ruleTable.getSelectionModel().getSelectedItem();
            if (selected != null) {
                configStore.deleteRule(selected.getHost());
                refreshRulesTable();
                monitorService.pushAllRulesToExtension();
                appendLog("已删除站点规则: " + selected.getHost());
            }
        });

        HBox toolbar = new HBox(10, addBtn, syncBtn, deleteBtn);
        container.getChildren().addAll(tip, ruleTable, toolbar);
        return container;
    }

    private ScrollPane buildSettingsTab() {
        AppConfig cfg = configStore.getConfig();

        VBox content = new VBox(16);
        content.setPadding(new Insets(16));

        // 通用与监控设置
        VBox generalCard = new VBox(10);
        generalCard.getStyleClass().add("card");
        Label generalTitle = new Label("基础与监测设置");
        generalTitle.getStyleClass().add("section-title");

        GridPane gGrid = new GridPane();
        gGrid.setHgap(12);
        gGrid.setVgap(10);

        TextField portField = new TextField(String.valueOf(cfg.getWsPort()));
        TextField stallField = new TextField(String.valueOf(cfg.getStallTimeoutSeconds()));
        CheckBox soundCheck = new CheckBox("检测到答题弹窗或卡顿时播放提示音");
        soundCheck.setSelected(cfg.isAlertSoundEnabled());
        CheckBox autoLocateCheck = new CheckBox("进入新页面未自动播放或视频在底端时，自动上下滚动查找并点击播放");
        autoLocateCheck.setSelected(cfg.isAutoLocateAndPlay());
        CheckBox autoResumeCheck = new CheckBox("视频意外暂停且无答题弹窗时自动尝试恢复播放");
        autoResumeCheck.setSelected(cfg.isAutoResumeOnUnexpectedPause());

        gGrid.add(new Label("本地 WebSocket 端口:"), 0, 0);
        gGrid.add(portField, 1, 0);
        gGrid.add(new Label("卡顿判定阈值 (秒):"), 0, 1);
        gGrid.add(stallField, 1, 1);

        Button copyPairingKey = new Button("复制浏览器配对密钥");
        Label pairingStatus = new Label();
        copyPairingKey.setOnAction(event -> SetupGuide.copy(configStore.getPairingKey(), pairingStatus,
                "请粘贴到浏览器扩展的配对设置"));
        gGrid.add(copyPairingKey, 0, 2);
        gGrid.add(pairingStatus, 1, 2);

        generalCard.getChildren().addAll(generalTitle, gGrid, soundCheck, autoLocateCheck, autoResumeCheck);

        // AI API 设置
        VBox aiCard = new VBox(10);
        aiCard.getStyleClass().add("card");
        Label aiTitle = new Label("AI API 设置（OpenAI 兼容接口）");
        aiTitle.getStyleClass().add("section-title");
        Label aiDesc = new Label("选择器识别与自动答题共用此接口。自动答题仅适用于在扩展中手动绑定的课程标签页，题干和选项会发送给所选模型。");
        aiDesc.getStyleClass().add("muted-text");
        aiDesc.setWrapText(true);

        CheckBox aiEnabledCheck = new CheckBox("启用 AI API 选择器识别兜底");
        aiEnabledCheck.setSelected(cfg.isAiEnabled());
        CheckBox aiQuizCheck = new CheckBox("启用 AI 自动答题并提交");
        aiQuizCheck.setSelected(cfg.isAiQuizEnabled());

        GridPane aiGrid = new GridPane();
        aiGrid.setHgap(12);
        aiGrid.setVgap(10);
        ColumnConstraints c1 = new ColumnConstraints(140);
        ColumnConstraints c2 = new ColumnConstraints();
        c2.setHgrow(Priority.ALWAYS);
        aiGrid.getColumnConstraints().addAll(c1, c2);

        TextField baseUrlField = new TextField(cfg.getAiBaseUrl());
        baseUrlField.setPromptText("例如 https://api.deepseek.com/v1 或 https://api.openai.com/v1");
        PasswordField apiKeyField = new PasswordField();
        apiKeyField.setText(cfg.getAiApiKey());
        apiKeyField.setPromptText("sk-...");
        TextField modelField = new TextField(cfg.getAiModel());
        modelField.setPromptText("例如 deepseek-chat / gpt-4o-mini / qwen-plus");

        aiGrid.add(new Label("API Base URL:"), 0, 0);
        aiGrid.add(baseUrlField, 1, 0);
        aiGrid.add(new Label("API Key:"), 0, 1);
        aiGrid.add(apiKeyField, 1, 1);
        aiGrid.add(new Label("模型名称 (Model):"), 0, 2);
        aiGrid.add(modelField, 1, 2);

        Label testResultLabel = new Label();
        testResultLabel.getStyleClass().add("muted-text");

        Button testAiBtn = new Button("测试 API 连接");
        testAiBtn.setOnAction(e -> {
            AppConfig temp;
            try {
                temp = buildConfigSnapshot(portField, stallField, soundCheck, autoLocateCheck, autoResumeCheck,
                    aiEnabledCheck, aiQuizCheck, baseUrlField, apiKeyField, modelField);
            } catch (IllegalArgumentException ex) {
                testResultLabel.setText(ex.getMessage());
                return;
            }
            testAiBtn.setDisable(true);
            testResultLabel.setText("正在测试连接...");
            new Thread(() -> {
                try {
                    String reply = aiSelectorService.testConnection(temp);
                    Platform.runLater(() -> {
                        testResultLabel.setText("连接成功，模型回复: " + reply);
                        testAiBtn.setDisable(false);
                    });
                } catch (Exception ex) {
                    Platform.runLater(() -> {
                        testResultLabel.setText("连接失败: " + ex.getMessage());
                        testAiBtn.setDisable(false);
                    });
                }
            }, "ai-test-thread").start();
        });

        Button saveBtn = new Button("保存设置");
        saveBtn.getStyleClass().add("btn-primary");
        saveBtn.setOnAction(e -> {
            try {
                int oldPort = configStore.getConfig().getWsPort();
                AppConfig updated = buildConfigSnapshot(portField, stallField, soundCheck, autoLocateCheck, autoResumeCheck,
                        aiEnabledCheck, aiQuizCheck, baseUrlField, apiKeyField, modelField);
                configStore.updateConfig(updated);
                wsPortLabel.setText("本地服务: ws://127.0.0.1:" + updated.getWsPort());
                if (oldPort != updated.getWsPort()) {
                    monitorService.startServer();
                    appendLog("WebSocket 端口已变更为 " + updated.getWsPort() + "，正在重启服务（请在浏览器插件弹窗中同步修改端口）。");
                } else {
                    appendLog("设置已保存。配置文件目录: " + configStore.getDataDir());
                }
                testResultLabel.setText(oldPort == updated.getWsPort() ? "设置已保存。" : "已保存，请同步修改扩展端口。");
            } catch (Exception ex) {
                testResultLabel.setText("保存失败: " + ex.getMessage());
            }
        });

        HBox btnRow = new HBox(10, saveBtn, testAiBtn, testResultLabel);
        btnRow.setAlignment(Pos.CENTER_LEFT);

        aiCard.getChildren().addAll(aiTitle, aiDesc, aiEnabledCheck, aiQuizCheck, aiGrid, btnRow);

        content.getChildren().addAll(generalCard, aiCard);

        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        return scroll;
    }

    private AppConfig buildConfigSnapshot(
            TextField portField, TextField stallField, CheckBox soundCheck, CheckBox autoLocateCheck, CheckBox autoResumeCheck,
            CheckBox aiEnabledCheck, CheckBox aiQuizCheck, TextField baseUrlField,
            PasswordField apiKeyField, TextField modelField) {
        AppConfig updated = new AppConfig();
        int port, stall;
        try {
            port = Integer.parseInt(portField.getText().trim());
            stall = Integer.parseInt(stallField.getText().trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("端口和卡顿阈值必须填写整数。");
        }
        if (port < 1024 || port > 65535) {
            throw new IllegalArgumentException("端口必须在 1024 ~ 65535 之间");
        }
        if (stall < 3 || stall > 300) {
            throw new IllegalArgumentException("卡顿阈值建议在 3 ~ 300 秒之间");
        }
        updated.setWsPort(port);
        updated.setStallTimeoutSeconds(stall);
        updated.setAutoSwitchEnabled(autoSwitchToggle.isSelected());
        updated.setAlertOnQuiz(quizAlertToggle.isSelected());
        updated.setAlertSoundEnabled(soundCheck.isSelected());
        updated.setAutoLocateAndPlay(autoLocateCheck.isSelected());
        updated.setAutoResumeOnUnexpectedPause(autoResumeCheck.isSelected());
        updated.setAiEnabled(aiEnabledCheck.isSelected());
        updated.setAiQuizEnabled(aiQuizCheck.isSelected());
        updated.setAiBaseUrl(baseUrlField.getText().trim());
        updated.setAiApiKey(apiKeyField.getText().trim());
        updated.setAiModel(modelField.getText().trim());
        return updated;
    }

    private void showRuleEditorDialog(SiteRule existing) {
        Dialog<SiteRule> dialog = new Dialog<>();
        dialog.setTitle(existing == null ? "新增站点规则" : "编辑站点规则");
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        grid.setPadding(new Insets(12));

        TextField hostField = new TextField(existing != null ? safe(existing.getHost()) : "");
        TextField videoField = new TextField(existing != null ? safe(existing.getVideoSelector()) : "");
        TextField catalogField = new TextField(existing != null ? safe(existing.getCatalogItemSelector()) : "");
        TextField activeField = new TextField(existing != null ? safe(existing.getActiveItemSelector()) : "");
        TextField nextField = new TextField(existing != null ? safe(existing.getNextButtonSelector()) : "");
        TextField quizField = new TextField(existing != null ? safe(existing.getQuizModalSelector()) : "");
        TextField videoEntryField = new TextField(existing != null ? safe(existing.getVideoEntrySelector()) : "");

        hostField.setPrefWidth(320);
        grid.add(new Label("域名 (如 learn.example.com):"), 0, 0);
        grid.add(hostField, 1, 0);
        grid.add(new Label("视频选择器 (可选):"), 0, 1);
        grid.add(videoField, 1, 1);
        grid.add(new Label("目录项选择器:"), 0, 2);
        grid.add(catalogField, 1, 2);
        grid.add(new Label("当前播放项选择器 (可选):"), 0, 3);
        grid.add(activeField, 1, 3);
        grid.add(new Label("下一集按钮选择器:"), 0, 4);
        grid.add(nextField, 1, 4);
        grid.add(new Label("答题弹窗选择器:"), 0, 5);
        grid.add(quizField, 1, 5);
        grid.add(new Label("视频入口选择器 (可选):"), 0, 6);
        grid.add(videoEntryField, 1, 6);

        dialog.getDialogPane().setContent(grid);
        dialog.setResultConverter(btn -> {
            if (btn == ButtonType.OK && !hostField.getText().isBlank()) {
                SiteRule r = new SiteRule(hostField.getText().trim());
                r.setVideoSelector(emptyToNull(videoField.getText()));
                r.setCatalogItemSelector(emptyToNull(catalogField.getText()));
                r.setActiveItemSelector(emptyToNull(activeField.getText()));
                r.setNextButtonSelector(emptyToNull(nextField.getText()));
                r.setQuizModalSelector(emptyToNull(quizField.getText()));
                r.setVideoEntrySelector(emptyToNull(videoEntryField.getText()));
                r.setSource("manual");
                return r;
            }
            return null;
        });

        Optional<SiteRule> result = dialog.showAndWait();
        result.ifPresent(rule -> {
            configStore.saveOrUpdateRule(rule);
            refreshRulesTable();
            monitorService.pushAllRulesToExtension();
            appendLog("已保存手动规则: " + rule.getHost());
        });
    }

    private void bindServiceCallbacks() {
        staleReport.setOnFinished(event -> resetMonitor());
        monitorService.setStartupFailure(() -> Platform.runLater(() -> {
            connBadge.setText("● 本地服务启动失败");
            guide.serverFailed();
        }));
        monitorService.setConnectionListener(connected -> Platform.runLater(() -> {
            connBadge.getStyleClass().removeAll("badge-online", "badge-offline");
            this.connected = connected;
            if (!connected) resetMonitor();
            guide.update(connected, videoFound);
            if (connected) {
                connBadge.setText("● 浏览器插件已连接");
                connBadge.getStyleClass().add("badge-online");
            } else {
                connBadge.setText("● 等待浏览器插件连接");
                connBadge.getStyleClass().add("badge-offline");
            }
        }));

        monitorService.setStatusListener(status -> Platform.runLater(() -> updateStatusCard(status)));
        monitorService.setLogListener(msg -> Platform.runLater(() -> appendLog(msg)));
        monitorService.setQuizBannerListener(msg -> Platform.runLater(() -> setQuizBanner(msg)));
        monitorService.setRulesChangedListener(() -> Platform.runLater(this::refreshRulesTable));
    }

    private void resetMonitor() {
        staleReport.stop();
        videoFound = false;
        guide.update(connected, false);
        pageTitleLabel.setText(connected ? "等待课程页面更新" : "浏览器扩展未连接");
        pageHostLabel.setText(connected ? "请刷新课程页，或通过扩展绑定当前标签页。" : "请按「使用引导」完成配对。");
        healthBadge.setText("待机中");
        healthBadge.getStyleClass().setAll("label", "badge", "badge-idle");
        videoProgressBar.setProgress(0);
        timeLabel.setText("00:00 / 00:00");
        catalogLabel.setText("目录状态：未识别");
        nextBtnLabel.setText("下一集按钮：未识别");
        setQuizBanner(null);
    }

    private void updateStatusCard(PlaybackStatus st) {
        if (!connected) return;
        staleReport.playFromStart();
        if (videoFound != st.isVideoFound()) {
            videoFound = st.isVideoFound();
            guide.update(true, videoFound);
        }
        pageTitleLabel.setText(st.getTitle() != null && !st.getTitle().isBlank() ? st.getTitle() : "未命名页面");
        pageHostLabel.setText((st.getHost() != null ? st.getHost() : "") + (st.getUrl() != null ? "  |  " + st.getUrl() : ""));

        double progress = (st.getDuration() > 0) ? Math.min(1.0, Math.max(0.0, st.getCurrentTime() / st.getDuration())) : 0;
        videoProgressBar.setProgress(progress);
        timeLabel.setText(formatSeconds(st.getCurrentTime()) + " / " + formatSeconds(st.getDuration()));

        if (st.getCatalogCount() > 0) {
            String idxText = st.getCurrentCatalogIndex() >= 0
                    ? "第 " + (st.getCurrentCatalogIndex() + 1) + " / " + st.getCatalogCount() + " 节"
                    : "共识别 " + st.getCatalogCount() + " 节";
            catalogLabel.setText("目录状态：" + idxText);
        } else {
            catalogLabel.setText("目录状态：未识别（可使用「点选目录项」或「AI 兜底」）");
        }
        nextBtnLabel.setText("下一集按钮：" + (st.isNextButtonFound() ? "已定位" : "未定位（将尝试通过目录切换）"));

        healthBadge.getStyleClass().removeAll("badge-idle", "badge-playing", "badge-warn", "badge-danger");
        switch (st.getHealthState()) {
            case "PLAYING" -> {
                healthBadge.setText("正常播放中");
                healthBadge.getStyleClass().add("badge-playing");
            }
            case "PAUSED" -> {
                healthBadge.setText("已暂停");
                healthBadge.getStyleClass().add("badge-warn");
            }
            case "STALLED" -> {
                healthBadge.setText("疑似卡顿");
                healthBadge.getStyleClass().add("badge-danger");
            }
            case "ENDED" -> {
                healthBadge.setText("已播放完毕");
                healthBadge.getStyleClass().add("badge-playing");
            }
            case "QUIZ_BLOCKED" -> {
                healthBadge.setText("发现答题弹窗");
                healthBadge.getStyleClass().add("badge-danger");
            }
            case "NO_VIDEO" -> {
                healthBadge.setText("未检测到视频");
                healthBadge.getStyleClass().add("badge-idle");
            }
            default -> {
                healthBadge.setText("待机中");
                healthBadge.getStyleClass().add("badge-idle");
            }
        }
    }

    private void setQuizBanner(String text) {
        if (text == null || text.isBlank()) {
            quizBanner.setVisible(false);
            quizBanner.setManaged(false);
        } else {
            quizBannerLabel.setText(text);
            quizBanner.setVisible(true);
            quizBanner.setManaged(true);
        }
    }

    private void refreshRulesTable() {
        ruleItems.setAll(configStore.getAllRules());
    }

    private void appendLog(String msg) {
        String line = "[" + LocalTime.now().format(TIME_FMT) + "] " + msg + "\n";
        logArea.appendText(line);
        if (logArea.getLength() > 100_000) {
            logArea.deleteText(0, logArea.getLength() - 80_000);
        }
    }

    private String formatSeconds(double sec) {
        if (Double.isNaN(sec) || sec <= 0) return "00:00";
        long total = Math.round(sec);
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        return h > 0 ? String.format("%02d:%02d:%02d", h, m, s) : String.format("%02d:%02d", m, s);
    }

    private String nullToDash(String s) {
        return (s == null || s.isBlank()) ? "-" : s;
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }

    private String emptyToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
