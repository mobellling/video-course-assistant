package com.coursehelper.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 浏览器插件实时上报的视频页面状态快照。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PlaybackStatus {
    private Integer tabId;
    private String documentId;
    private Integer videoFrameId;
    private String videoDocumentId;
    private String videoUrl;
    private String videoId;
    private String url;
    private String host;
    private String title;
    private boolean videoFound;
    private boolean paused;
    private boolean ended;
    private double currentTime;
    private double duration;
    private double playbackRate = 1.0;
    private int readyState;
    private boolean quizDetected;
    private String quizText;
    private String quizDocumentId;
    private String quizBindingId;
    private QuizQuestion quizQuestion;
    private int catalogCount;
    private int currentCatalogIndex = -1;
    private boolean nextButtonFound;
    private boolean videoEntryAllowed;
    private String frameType; // top / iframe

    // 由桌面端状态机计算出的派生状态
    private String healthState = "IDLE"; // IDLE, PLAYING, PAUSED, STALLED, ENDED, QUIZ_BLOCKED, NO_VIDEO
    private long lastUpdatedEpochMs;

    public Integer getTabId() {
        return tabId;
    }

    public void setTabId(Integer tabId) {
        this.tabId = tabId;
    }

    public String getDocumentId() { return documentId; }
    public void setDocumentId(String documentId) { this.documentId = documentId; }
    public Integer getVideoFrameId() { return videoFrameId; }
    public void setVideoFrameId(Integer videoFrameId) { this.videoFrameId = videoFrameId; }
    public String getVideoDocumentId() { return videoDocumentId; }
    public void setVideoDocumentId(String videoDocumentId) { this.videoDocumentId = videoDocumentId; }
    public String getVideoUrl() { return videoUrl; }
    public void setVideoUrl(String videoUrl) { this.videoUrl = videoUrl; }
    public String getVideoId() { return videoId; }
    public void setVideoId(String videoId) { this.videoId = videoId; }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public boolean isVideoFound() {
        return videoFound;
    }

    public void setVideoFound(boolean videoFound) {
        this.videoFound = videoFound;
    }

    public boolean isPaused() {
        return paused;
    }

    public void setPaused(boolean paused) {
        this.paused = paused;
    }

    public boolean isEnded() {
        return ended;
    }

    public void setEnded(boolean ended) {
        this.ended = ended;
    }

    public double getCurrentTime() {
        return currentTime;
    }

    public void setCurrentTime(double currentTime) {
        this.currentTime = currentTime;
    }

    public double getDuration() {
        return duration;
    }

    public void setDuration(double duration) {
        this.duration = duration;
    }

    public double getPlaybackRate() {
        return playbackRate;
    }

    public void setPlaybackRate(double playbackRate) {
        this.playbackRate = playbackRate;
    }

    public int getReadyState() {
        return readyState;
    }

    public void setReadyState(int readyState) {
        this.readyState = readyState;
    }

    public boolean isQuizDetected() {
        return quizDetected;
    }

    public void setQuizDetected(boolean quizDetected) {
        this.quizDetected = quizDetected;
    }

    public String getQuizText() {
        return quizText;
    }

    public void setQuizText(String quizText) {
        this.quizText = quizText;
    }

    public String getQuizDocumentId() { return quizDocumentId; }
    public void setQuizDocumentId(String quizDocumentId) { this.quizDocumentId = quizDocumentId; }
    public String getQuizBindingId() { return quizBindingId; }
    public void setQuizBindingId(String quizBindingId) { this.quizBindingId = quizBindingId; }
    public QuizQuestion getQuizQuestion() { return quizQuestion; }
    public void setQuizQuestion(QuizQuestion quizQuestion) { this.quizQuestion = quizQuestion; }

    public int getCatalogCount() {
        return catalogCount;
    }

    public void setCatalogCount(int catalogCount) {
        this.catalogCount = catalogCount;
    }

    public int getCurrentCatalogIndex() {
        return currentCatalogIndex;
    }

    public void setCurrentCatalogIndex(int currentCatalogIndex) {
        this.currentCatalogIndex = currentCatalogIndex;
    }

    public boolean isNextButtonFound() {
        return nextButtonFound;
    }

    public boolean isVideoEntryAllowed() { return videoEntryAllowed; }
    public void setVideoEntryAllowed(boolean videoEntryAllowed) { this.videoEntryAllowed = videoEntryAllowed; }

    public void setNextButtonFound(boolean nextButtonFound) {
        this.nextButtonFound = nextButtonFound;
    }

    public String getFrameType() {
        return frameType;
    }

    public void setFrameType(String frameType) {
        this.frameType = frameType;
    }

    public String getHealthState() {
        return healthState;
    }

    public void setHealthState(String healthState) {
        this.healthState = healthState;
    }

    public long getLastUpdatedEpochMs() {
        return lastUpdatedEpochMs;
    }

    public void setLastUpdatedEpochMs(long lastUpdatedEpochMs) {
        this.lastUpdatedEpochMs = lastUpdatedEpochMs;
    }
}
