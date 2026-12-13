package com.coursehelper;

/**
 * 独立启动入口类（不继承 javafx.application.Application），
 * 避免直接运行主类时触发 JavaFX 模块路径检查报错。
 */
public class Launcher {
    public static void main(String[] args) {
        MainApp.launch(MainApp.class, args);
    }
}
