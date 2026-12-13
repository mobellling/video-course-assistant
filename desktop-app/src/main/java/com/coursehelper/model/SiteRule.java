package com.coursehelper.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 针对单个域名保存的页面元素定位规则。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SiteRule {
    private String host;
    private String videoSelector;
    private String catalogItemSelector;
    private String activeItemSelector;
    private String nextButtonSelector;
    private String videoEntrySelector;
    private String quizModalSelector;
    /** 规则来源: builtin / manual / ai */
    private String source = "manual";
    private String updatedAt;

    public SiteRule() {
    }

    public SiteRule(String host) {
        this.host = host;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public String getVideoSelector() {
        return videoSelector;
    }

    public void setVideoSelector(String videoSelector) {
        this.videoSelector = videoSelector;
    }

    public String getCatalogItemSelector() {
        return catalogItemSelector;
    }

    public void setCatalogItemSelector(String catalogItemSelector) {
        this.catalogItemSelector = catalogItemSelector;
    }

    public String getActiveItemSelector() {
        return activeItemSelector;
    }

    public void setActiveItemSelector(String activeItemSelector) {
        this.activeItemSelector = activeItemSelector;
    }

    public String getNextButtonSelector() {
        return nextButtonSelector;
    }

    public void setNextButtonSelector(String nextButtonSelector) {
        this.nextButtonSelector = nextButtonSelector;
    }

    public String getVideoEntrySelector() {
        return videoEntrySelector;
    }

    public void setVideoEntrySelector(String videoEntrySelector) {
        this.videoEntrySelector = videoEntrySelector;
    }

    public String getQuizModalSelector() {
        return quizModalSelector;
    }

    public void setQuizModalSelector(String quizModalSelector) {
        this.quizModalSelector = quizModalSelector;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(String updatedAt) {
        this.updatedAt = updatedAt;
    }
}
