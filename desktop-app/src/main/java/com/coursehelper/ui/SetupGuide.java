package com.coursehelper.ui;

import com.coursehelper.config.ConfigStore;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.*;

import java.awt.Desktop;
import java.nio.file.Files;
import java.nio.file.Path;

final class SetupGuide extends ScrollPane {
    private final ConfigStore store;
    private final Label headline = new Label();
    private final Label hint = new Label();
    private final Label feedback = new Label();
    private final Label port = new Label();
    private final Button monitor = new Button("进入实时监控  →");
    private final Label[] markers = {new Label(), new Label(), new Label()};

    SetupGuide(ConfigStore store, Runnable openMonitor) {
        this.store = store;
        headline.getStyleClass().add("guide-title");
        hint.getStyleClass().add("guide-hint");
        hint.setWrapText(true);
        monitor.setOnAction(e -> openMonitor.run());
        monitor.getStyleClass().add("guide-action");
        monitor.setMinWidth(USE_PREF_SIZE);
        VBox summary = new VBox(5, headline, hint);
        HBox.setHgrow(summary, Priority.ALWAYS);
        HBox banner = new HBox(18, summary, monitor);
        banner.setAlignment(Pos.CENTER_LEFT);
        banner.getStyleClass().add("guide-banner");

        Button folder = new Button("打开扩展文件夹");
        folder.getStyleClass().add("btn-primary");
        folder.setOnAction(e -> {
            try {
                Desktop.getDesktop().open(extensionPath().toFile());
                feedback.setText("请在加载扩展时选择此文件夹。");
            } catch (Exception ex) {
                feedback.setText("无法打开文件夹，请检查应用目录下的 browser-extension 是否完整。");
            }
        });
        Button path = new Button("复制文件夹路径");
        path.setOnAction(e -> {
            try {
                copy(extensionPath().toString(), feedback, "已复制路径，请粘贴到文件夹窗口。");
            } catch (IllegalStateException ex) {
                feedback.setText(ex.getMessage());
            }
        });
        feedback.getStyleClass().add("muted-text");
        feedback.setWrapText(true);
        feedback.setMaxWidth(270);
        Button chrome = new Button("复制 Chrome 地址");
        Button edge = new Button("复制 Edge 地址");
        chrome.setOnAction(e -> copy("chrome://extensions/", feedback, "请粘贴到 Chrome 地址栏，按回车打开。"));
        edge.setOnAction(e -> copy("edge://extensions/", feedback, "请粘贴到 Edge 地址栏，按回车打开。"));
        Button key = new Button("复制配对密钥");
        key.getStyleClass().add("btn-primary");
        Label copied = new Label();
        key.setOnAction(e -> copy(store.getPairingKey(), copied, "已复制，请只粘贴到本助手扩展。"));
        Button live = new Button("查看播放状态");
        live.setOnAction(e -> openMonitor.run());

        VBox body = new VBox(12, banner,
            step(0, "加载浏览器扩展",
                "在地址栏打开 chrome://extensions 或 edge://extensions，开启「开发者模式」。\n点击「加载已解压的扩展程序」，选择 browser-extension 文件夹。已安装可跳过。",
                chrome, edge, folder, path, feedback),
            step(1, "连接桌面助手",
                "从浏览器工具栏的「扩展」打开课程视频助手，粘贴配对密钥，核对端口后点击「保存重连」。",
                key, port, copied),
            step(2, "打开课程并播放视频",
                "刷新已打开的课程页，点击播放。若识别到其他视频，在目标课程页打开扩展，点击「绑定当前标签页」。",
                live, new Label("基础播放监控无需配置 AI。")));
        body.setPadding(new Insets(18));
        setContent(body);
        setFitToWidth(true);
        update(false, false);
    }

    private HBox step(int index, String title, String text, Control... actions) {
        Label number = markers[index];
        number.setMinSize(34, 34);
        number.setAlignment(Pos.CENTER);
        Label heading = new Label(title);
        heading.getStyleClass().add("card-title");
        Label detail = new Label(text);
        detail.setWrapText(true);
        detail.getStyleClass().add("guide-copy");
        FlowPane buttons = new FlowPane(12, 5, actions);
        buttons.setAlignment(Pos.CENTER_LEFT);
        buttons.setPrefWrapLength(500);
        VBox content = new VBox(7, heading, detail, buttons);
        HBox.setHgrow(content, Priority.ALWAYS);
        HBox row = new HBox(16, number, content);
        row.getStyleClass().add("card");
        return row;
    }

    void update(boolean connected, boolean video) {
        port.setText("桌面端口  " + store.getConfig().getWsPort());
        headline.setText(video ? "已识别课程视频" : connected ? "已连接，等待课程视频" : "开始使用课程视频助手");
        hint.setText(video ? "进入实时监控，核对课程标题、进度和下一集按钮。" :
            connected ? "前两步已完成。播放视频后，这里会自动更新。" : "等待扩展连接。首次使用请按下方步骤操作，配对后可自动重连。");
        for (int i = 0; i < markers.length; i++) {
            boolean done = video || (connected && i < 2);
            markers[i].setText(done ? "✓" : String.valueOf(i + 1));
            markers[i].getStyleClass().setAll("label", "guide-number", done ? "badge-online" : "badge-playing");
        }
    }

    void serverFailed() {
        headline.setText("本地服务启动失败");
        hint.setText("请检查是否已启动另一个助手，或在设置中更换端口并同步修改扩展端口。详情见运行日志。");
    }

    static void copy(String value, Label label, String message) {
        try {
            ClipboardContent data = new ClipboardContent();
            data.putString(value);
            if (Clipboard.getSystemClipboard().setContent(data)) {
                label.setText(message);
                return;
            }
        } catch (RuntimeException ignored) {
            // Clipboard may temporarily be locked by another application.
        }
        label.setText("剪贴板不可用，请重试。");
    }

    static Path extensionPath() {
        String exe = System.getProperty("jpackage.app-path");
        Path base = exe == null ? Path.of("").toAbsolutePath() : Path.of(exe).getParent();
        if (exe == null && Files.isDirectory(base.resolve("../browser-extension"))) base = base.getParent();
        Path folder = base.resolve("browser-extension");
        if (!Files.isRegularFile(folder.resolve("manifest.json"))) {
            throw new IllegalStateException("找不到 browser-extension，请完整解压应用后重试。");
        }
        return folder;
    }
}
