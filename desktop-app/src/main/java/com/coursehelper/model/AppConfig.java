package com.coursehelper.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 应用程序全局配置，持久化保存为 JSON。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class AppConfig {
    private int wsPort = 18765;
    private boolean autoSwitchEnabled = true;
    private boolean autoLocateAndPlay = true;
    private boolean autoResumeOnUnexpectedPause = false;
    private int stallTimeoutSeconds = 12;
    private boolean alertOnQuiz = true;
    private boolean alertSoundEnabled = true;

    // 选择器识别和自动答题共用同一组 AI API 凭据。
    private boolean aiEnabled = false;
    private boolean aiQuizEnabled = false;
    private String aiBaseUrl = "https://api.openai.com/v1";
    private String aiApiKey = "";
    private String aiModel = "gpt-4o-mini";

    public int getWsPort() {
        return wsPort;
    }

    public void setWsPort(int wsPort) {
        this.wsPort = wsPort;
    }

    public boolean isAutoSwitchEnabled() {
        return autoSwitchEnabled;
    }

    public void setAutoSwitchEnabled(boolean autoSwitchEnabled) {
        this.autoSwitchEnabled = autoSwitchEnabled;
    }

    public boolean isAutoLocateAndPlay() {
        return autoLocateAndPlay;
    }

    public void setAutoLocateAndPlay(boolean autoLocateAndPlay) {
        this.autoLocateAndPlay = autoLocateAndPlay;
    }

    public boolean isAutoResumeOnUnexpectedPause() {
        return autoResumeOnUnexpectedPause;
    }

    public void setAutoResumeOnUnexpectedPause(boolean autoResumeOnUnexpectedPause) {
        this.autoResumeOnUnexpectedPause = autoResumeOnUnexpectedPause;
    }

    public int getStallTimeoutSeconds() {
        return stallTimeoutSeconds;
    }

    public void setStallTimeoutSeconds(int stallTimeoutSeconds) {
        this.stallTimeoutSeconds = stallTimeoutSeconds;
    }

    public boolean isAlertOnQuiz() {
        return alertOnQuiz;
    }

    public void setAlertOnQuiz(boolean alertOnQuiz) {
        this.alertOnQuiz = alertOnQuiz;
    }

    public boolean isAlertSoundEnabled() {
        return alertSoundEnabled;
    }

    public void setAlertSoundEnabled(boolean alertSoundEnabled) {
        this.alertSoundEnabled = alertSoundEnabled;
    }

    public boolean isAiEnabled() {
        return aiEnabled;
    }

    public void setAiEnabled(boolean aiEnabled) {
        this.aiEnabled = aiEnabled;
    }

    public boolean isAiQuizEnabled() {
        return aiQuizEnabled;
    }

    public void setAiQuizEnabled(boolean aiQuizEnabled) {
        this.aiQuizEnabled = aiQuizEnabled;
    }

    public String getAiBaseUrl() {
        return aiBaseUrl;
    }

    public void setAiBaseUrl(String aiBaseUrl) {
        this.aiBaseUrl = aiBaseUrl;
    }

    public String getAiApiKey() {
        return aiApiKey;
    }

    public void setAiApiKey(String aiApiKey) {
        this.aiApiKey = aiApiKey;
    }

    public String getAiModel() {
        return aiModel;
    }

    public void setAiModel(String aiModel) {
        this.aiModel = aiModel;
    }
}
