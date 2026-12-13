package com.coursehelper.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * 桌面软件与浏览器扩展之间的统一 WebSocket 消息信封。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class WsMessage {
    private String type;
    private JsonNode payload;
    private String requestId;

    public WsMessage() {
    }

    public WsMessage(String type, JsonNode payload) {
        this.type = type;
        this.payload = payload;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public JsonNode getPayload() {
        return payload;
    }

    public void setPayload(JsonNode payload) {
        this.payload = payload;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }
}
