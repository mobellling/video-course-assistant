package com.coursehelper;

import com.coursehelper.config.ConfigStore;
import com.coursehelper.service.AiSelectorService;
import com.coursehelper.service.AlertService;
import com.coursehelper.service.PlaybackMonitorService;
import com.coursehelper.ui.MainView;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.stage.Stage;

/**
 * JavaFX 桌面端主程序。
 */
public class MainApp extends Application {
    private PlaybackMonitorService monitorService;

    @Override
    public void start(Stage primaryStage) {
        ConfigStore configStore = new ConfigStore();
        AlertService alertService = new AlertService();
        AiSelectorService aiSelectorService = new AiSelectorService();
        monitorService = new PlaybackMonitorService(configStore, alertService, aiSelectorService);

        MainView mainView = new MainView(configStore, monitorService, aiSelectorService);

        Scene scene = new Scene(mainView.getRoot(), 1000, 720);
        scene.getStylesheets().add(getClass().getResource("/styles/app.css").toExternalForm());

        primaryStage.getIcons().add(new javafx.scene.image.Image(getClass().getResource("/course.png").toExternalForm()));
        primaryStage.setTitle("课程视频自动切换助手 (Video Course Assistant)");
        primaryStage.setMinWidth(860);
        primaryStage.setMinHeight(620);
        primaryStage.setScene(scene);
        primaryStage.setOnCloseRequest(e -> {
            monitorService.shutdown();
            Platform.exit();
            System.exit(0);
        });
        primaryStage.show();

        // 启动本地 WebSocket 联动服务
        monitorService.startServer();
    }

    @Override
    public void stop() {
        if (monitorService != null) {
            monitorService.shutdown();
        }
    }
}
