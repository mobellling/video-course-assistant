package com.coursehelper.ui;

import com.coursehelper.config.ConfigStore;
import com.coursehelper.model.PageFlow;
import com.coursehelper.model.PageFlow.Step;
import com.coursehelper.service.HtmlButtons;
import com.coursehelper.service.PlaybackMonitorService;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.stage.FileChooser;

import java.io.File;
import java.util.List;
import java.util.Locale;

final class FlowEditor extends ScrollPane {
    private final ConfigStore store;
    private final PlaybackMonitorService service;
    private final TextField page = new TextField();
    private final ComboBox<String> saved = new ComboBox<>();
    private final ListView<Step> steps = new ListView<>();
    private final CheckBox auto = new CheckBox("自动查找视频时执行");
    private final CheckBox play = new CheckBox("完成后查找并播放");
    private final Label notice = new Label("先在扩展中绑定标签页，再读取当前页。导入的文件仅在本机解析。");
    private Image screenshot;

    FlowEditor(ConfigStore store, PlaybackMonitorService service) {
        this.store = store;
        this.service = service;
        setFitToWidth(true);
        setFitToHeight(true);
        page.setPromptText("输入完整网址，保存时忽略 ? 参数和 # 片段");
        HBox.setHgrow(page, Priority.ALWAYS);
        saved.setPromptText("已保存的流程");
        saved.setPrefWidth(190);
        saved.getItems().setAll(store.flowPages());
        saved.setOnAction(e -> {
            String key = saved.getValue();
            if (key != null) {
                saved.setValue(null);
                attempt(() -> load(key));
            }
        });
        var address = row(button("读取当前页", () -> load(service.getLatestStatus().getUrl())),
                page, button("载入", () -> load(page.getText())), saved);
        var sources = new FlowPane(8, 8, button("网页点选", () -> send("pick")), button("导入 HTML", this::html),
                button("导入截图", this::image), button("截图标点", this::point),
                button("添加点击", () -> edit(-1, "click", "", "")),
                button("等待", () -> edit(-1, "wait", "1000", "")),
                button("滚动", () -> edit(-1, "scroll", "500", "")));
        Label title = new Label("创建第一个网页流程");
        title.getStyleClass().add("card-title");
        Label hint = new Label("绑定并读取网页，点选按钮或导入文件，再按顺序添加步骤。");
        Label sample = new Label("示例     点击「2 视频」     →     等待 1000 毫秒     →     查找并播放");
        sample.getStyleClass().add("guide-copy");
        VBox intro = new VBox(12, title, hint, sample);
        intro.setAlignment(Pos.CENTER);
        steps.setPlaceholder(intro);
        steps.setStyle("-fx-background-color: white; -fx-background-radius: 10; -fx-border-color: #dbe4f0; -fx-border-radius: 10; -fx-padding: 6;");
        steps.setFixedCellSize(40);
        steps.setCellFactory(v -> new ListCell<>() {
            @Override protected void updateItem(Step s, boolean empty) {
                super.updateItem(s, empty);
                setText(empty || s == null ? null : String.format("%02d     %s", getIndex()+1, describe(s)));
            }
        });
        steps.setOnMouseClicked(e -> { if (e.getClickCount() == 2) modify(); });
        steps.setMinHeight(130);
        steps.setPrefHeight(215);
        VBox.setVgrow(steps, Priority.ALWAYS);
        var order = row(button("上移", () -> move(-1)), button("下移", () -> move(1)),
                button("编辑", this::modify), button("移除步骤", () -> steps.getItems().remove(selected())),
                play, auto);
        play.setSelected(true);
        var run = button("运行一次", () -> send("run"));
        run.getStyleClass().add("btn-primary");
        var actions = row(run, button("停止", () -> send("stop")), button("保存流程", () -> persist(false)),
                button("删除流程", () -> persist(true)));
        notice.setWrapText(true);
        notice.getStyleClass().add("muted-text");
        var pane = new VBox(12, address, sources, steps, order, actions, notice);
        pane.setPadding(new Insets(18));
        setContent(pane);
        service.setFlowListener(data -> Platform.runLater(() -> {
            if (data.has("message")) notice.setText(data.path("message").asText());
            else attempt(() -> {
                if (!PageFlow.scope(page.getText()).equals(data.path("page").asText()))
                    throw new IllegalArgumentException("页面已改变，请重新点选");
                put(-1, new Step("click", data.path("selector").asText(), data.path("label").asText()));
            });
        }));
    }

    private static String describe(Step s) {
        return switch (s.kind()) {
            case "wait" -> "等待     " + s.target() + " 毫秒";
            case "scroll" -> "滚动     " + s.target() + " 像素";
            case "point" -> "按位置点击     " + s.label() + "     ·     " + s.target() + "  (%)";
            default -> "点击     " + s.label() + "     ·     " + s.target();
        };
    }

    @FunctionalInterface private interface Action { void run() throws Exception; }
    private void attempt(Action action) {
        try { action.run(); }
        catch (NumberFormatException e) { notice.setText("请填写有效数字"); }
        catch (Exception e) { notice.setText("未完成 · " + e.getMessage()); }
    }
    private Button button(String title, Action action) {
        Button b = new Button(title);
        b.setOnAction(e -> attempt(action));
        return b;
    }
    private HBox row(javafx.scene.Node... nodes) {
        var box = new HBox(8, nodes);
        box.setAlignment(Pos.CENTER_LEFT);
        return box;
    }
    private int selected() {
        int index = steps.getSelectionModel().getSelectedIndex();
        if (index < 0) throw new IllegalArgumentException("请先选择步骤");
        return index;
    }
    private void move(int delta) {
        int i = selected(), j = i + delta;
        if (j < 0 || j >= steps.getItems().size()) return;
        var item = steps.getItems().remove(i);
        steps.getItems().add(j, item);
        steps.getSelectionModel().select(j);
        steps.scrollTo(j);
    }
    private void put(int i, Step step) {
        if (i < 0) {
            i = steps.getItems().size();
            if (i >= 30) throw new IllegalArgumentException("最多添加 30 步");
            steps.getItems().add(step);
        } else steps.getItems().set(i, step);
        steps.getSelectionModel().select(i);
        steps.scrollTo(i);
        notice.setText("已更新第 " + (i+1) + " 步，保存后可在下次使用。");
    }
    private void modify() {
        attempt(() -> {
            int i = selected();
            Step s = steps.getItems().get(i);
            edit(i, s.kind(), s.target(), s.label());
        });
    }
    private void edit(int i, String kind, String value, String text) {
        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(getScene().getWindow());
        dialog.setTitle(i < 0 ? "添加步骤" : "修改步骤");
        var target = new TextField(value);
        var label = new TextField(text);
        String hint = switch (kind) {
            case "wait" -> "等待时间（毫秒，100 至 15000）";
            case "scroll" -> "滚动像素（正数向下，负数向上）";
            case "point" -> "位置百分比（横向,纵向）";
            default -> "CSS 选择器，例如 #dct2 或 button";
        };
        var body = new VBox(8, new Label(hint), target);
        body.setPrefWidth(410);
        if (kind.equals("click") || kind.equals("point"))
            body.getChildren().addAll(new Label("按钮完整文字或无障碍名称（执行时核对）"), label);
        dialog.getDialogPane().setContent(body);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        if (dialog.showAndWait().orElse(null) == ButtonType.OK)
            put(i, new Step(kind, target.getText(), label.getText()));
    }
    private PageFlow draft() {
        return new PageFlow(page.getText(), auto.isSelected(), play.isSelected(), steps.getItems());
    }
    private boolean confirm(String text) {
        var alert = new Alert(Alert.AlertType.CONFIRMATION, text, ButtonType.OK, ButtonType.CANCEL);
        alert.initOwner(getScene().getWindow());
        alert.setHeaderText("网页流程");
        return alert.showAndWait().orElse(null) == ButtonType.OK;
    }
    private void load(String url) {
        String key = PageFlow.scope(url);
        PageFlow flow = store.flowFor(key);
        if (page.getText().isBlank() && !steps.getItems().isEmpty() && flow == null) {
            page.setText(key);
            notice.setText("已为当前草稿设置网址");
            return;
        }
        if (!steps.getItems().isEmpty() && !confirm("载入页面会替换当前编辑内容，继续吗？")) return;
        page.setText(key);
        steps.getItems().setAll(flow == null ? List.of() : flow.steps());
        play.setSelected(flow == null || flow.play());
        auto.setSelected(flow != null && flow.automatic());
        screenshot = null;
        notice.setText(flow == null ? "新流程 · 可直接点选网页按钮，或导入本地文件。" : "已载入 " + key);
    }
    private void persist(boolean delete) throws Exception {
        String key = PageFlow.scope(page.getText());
        if (delete && !confirm("删除 " + key + " 的已保存流程？")) return;
        store.updateFlow(key, delete ? null : draft());
        page.setText(key);
        saved.setValue(null);
        saved.getItems().setAll(store.flowPages());
        if (delete) { steps.getItems().clear(); auto.setSelected(false); }
        notice.setText(delete ? "已删除流程" : "已保存 · 同一站点和路径下的所有章节共用该流程");
    }
    private void send(String operation) {
        String key = operation.equals("stop") ? "" : PageFlow.scope(page.getText());
        if (!service.sendFlow(operation, key, operation.equals("run") ? draft() : null))
            throw new IllegalArgumentException("请确认扩展已配对、已绑定标签页且网址与当前页一致");
        notice.setText("已发送请求，请查看浏览器。");
    }

    private File choose(String title, String... patterns) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(title, patterns));
        return chooser.showOpenDialog(getScene().getWindow());
    }
    private void html() throws Exception {
        File file = choose("导入本地网页", "*.html", "*.htm");
        if (file == null) return;
        var buttons = HtmlButtons.read(file);
        if (buttons.isEmpty()) throw new IllegalArgumentException("没有可识别的按钮，请尝试网页点选");
        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(getScene().getWindow());
        dialog.setTitle("选择网页按钮");
        var list = new ListView<Step>();
        list.getItems().setAll(buttons);
        list.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        list.setCellFactory(v -> new ListCell<>() {
            @Override protected void updateItem(Step s, boolean empty) {
                super.updateItem(s, empty);
                setText(empty || s == null ? null : describe(s));
            }
        });
        var search = new TextField();
        search.setPromptText("筛选文字或选择器，按 Ctrl 多选");
        search.textProperty().addListener((o,a,b) -> list.getItems().setAll(
                buttons.stream().filter(s -> describe(s).contains(b.strip())).toList()));
        var content = new VBox(8, search, list);
        content.setPrefSize(560, 380);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        if (dialog.showAndWait().orElse(null) == ButtonType.OK) {
            var selected = list.getSelectionModel().getSelectedItems();
            if (steps.getItems().size()+selected.size()>30) throw new IllegalArgumentException("合计最多 30 步");
            selected.forEach(step -> put(-1, step));
        }
    }
    private void image() {
        File file = choose("导入网页可视区截图", "*.png", "*.jpg", "*.jpeg");
        if (file == null) return;
        var img = new Image(file.toURI().toString(), 1800, 1200, true, true);
        if (img.isError()) throw new IllegalArgumentException("图片无法读取");
        screenshot = img;
        point();
    }
    private void point() {
        if (screenshot == null) throw new IllegalArgumentException("请先导入网页可视区截图");
        var dialog = new Dialog<ButtonType>();
        dialog.initOwner(getScene().getWindow());
        dialog.setTitle("点击按钮位置 · 仅使用网页可视区截图，裁去浏览器工具栏和桌面");
        ImageView view = new ImageView(screenshot);
        view.setPreserveRatio(true);
        view.setFitWidth(Math.min(920, getScene().getWidth() * .88));
        view.setFitHeight(getScene().getHeight() * .65);
        Circle marker = new Circle(7, Color.web("#2563eb"));
        marker.setStroke(Color.WHITE);
        marker.setMouseTransparent(true);
        marker.setVisible(false);
        var pane = new Pane(view, marker);
        var pos = new Label("请选择目标位置，保持浏览器布局和滚动位置一致。");
        dialog.getDialogPane().setContent(new VBox(8, pane, pos));
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        var ok = dialog.getDialogPane().lookupButton(ButtonType.OK);
        ok.setDisable(true);
        view.setOnMouseClicked(e -> {
            marker.setCenterX(e.getX());
            marker.setCenterY(e.getY());
            marker.setVisible(true);
            pos.setText(String.format(Locale.ROOT, "%.3f,%.3f", e.getX()*100/view.getLayoutBounds().getWidth(),
                    e.getY()*100/view.getLayoutBounds().getHeight()));
            ok.setDisable(false);
        });
        if (dialog.showAndWait().orElse(null) == ButtonType.OK) edit(-1, "point", pos.getText(), "");
    }
}
