package com.coursehelper.server;

import com.coursehelper.model.WsMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.framing.CloseFrame;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshakeBuilder;
import org.java_websocket.server.WebSocketServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 仅监听本机回环地址 127.0.0.1 的 WebSocket 服务端，负责与浏览器扩展实时双向通信。
 */
public class BridgeWebSocketServer extends WebSocketServer {
    private static final long AUTH_TIMEOUT_NANOS = 10_000_000_000L;
    private static final SecureRandom RANDOM = new SecureRandom();
    private record Challenge(String nonce, long startedAt) {}

    private final ObjectMapper mapper = new ObjectMapper();
    private final Set<WebSocket> clients = new CopyOnWriteArraySet<>();
    private final SecretKeySpec pairingKey;

    private Consumer<Boolean> connectionListener;
    private Runnable startupFailure;
    private volatile boolean started;

    public void setStartupFailure(Runnable listener) {
        startupFailure = listener;
    }
    private BiConsumer<WebSocket, WsMessage> messageListener;
    private Consumer<String> logListener;

    public BridgeWebSocketServer(int port, String pairingKey) {
        super(new InetSocketAddress("127.0.0.1", port));
        this.pairingKey = new SecretKeySpec(HexFormat.of().parseHex(pairingKey), "HmacSHA256");
        setReuseAddr(true);
    }

    public void setConnectionListener(Consumer<Boolean> connectionListener) {
        this.connectionListener = connectionListener;
    }

    public void setMessageListener(BiConsumer<WebSocket, WsMessage> messageListener) {
        this.messageListener = messageListener;
    }

    public void setLogListener(Consumer<String> logListener) {
        this.logListener = logListener;
    }

    @Override
    public ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(WebSocket conn, Draft draft,
            ClientHandshake handshake) throws InvalidDataException {
        if (!handshake.getFieldValue("Origin").matches("chrome-extension://[a-p]{32}")) {
            throw new InvalidDataException(CloseFrame.POLICY_VALIDATION, "Extension origin required");
        }
        return super.onWebsocketHandshakeReceivedAsServer(conn, draft, handshake);
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        byte[] nonce = new byte[32];
        RANDOM.nextBytes(nonce);
        Challenge challenge = new Challenge(HexFormat.of().formatHex(nonce), System.nanoTime());
        conn.setAttachment(challenge);
        sendMessage(conn, "AUTH_CHALLENGE", Map.of("nonce", challenge.nonce()), null);
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        if (clients.remove(conn)) {
            emitLog("浏览器扩展已断开");
            notifyConnectionState();
        }
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        if (!clients.contains(conn)) {
            authenticate(conn, message);
            return;
        }
        try {
            WsMessage wsMsg = mapper.readValue(message, WsMessage.class);
            if (messageListener != null) {
                messageListener.accept(conn, wsMsg);
            }
        } catch (Exception e) {
            emitLog("解析浏览器消息失败: " + e.getMessage());
        }
    }

    private void authenticate(WebSocket conn, String message) {
        try {
            Challenge challenge = conn.getAttachment();
            conn.setAttachment(null);
            if (challenge != null && message.length() <= 512
                    && System.nanoTime() - challenge.startedAt() <= AUTH_TIMEOUT_NANOS) {
                WsMessage response = mapper.readValue(message, WsMessage.class);
                if (response != null && "AUTH_RESPONSE".equals(response.getType()) && response.getPayload() != null) {
                    String clientNonce = response.getPayload().path("nonce").asText("");
                    String proof = response.getPayload().path("proof").asText("");
                    if (clientNonce.matches("[0-9a-f]{64}") && proof.matches("[0-9a-f]{64}")
                            && MessageDigest.isEqual(HexFormat.of().parseHex(proof),
                                    sign("extension", challenge.nonce(), clientNonce))) {
                        String serverProof = HexFormat.of().formatHex(sign("desktop", challenge.nonce(), clientNonce));
                        if (sendMessage(conn, "AUTH_OK", Map.of("proof", serverProof), null)) {
                            clients.add(conn);
                            if (!conn.isOpen()) clients.remove(conn);
                            notifyConnectionState();
                            if (clients.contains(conn)) emitLog("浏览器扩展已配对连接");
                            return;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // 认证消息可能含密钥证明，不写入日志。
        }
        conn.close(CloseFrame.POLICY_VALIDATION, "Pairing failed");
    }

    private byte[] sign(String role, String serverNonce, String clientNonce) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(pairingKey);
        return mac.doFinal((role + ":" + serverNonce + ":" + clientNonce).getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        if (conn == null && !started && startupFailure != null) startupFailure.run();
        emitLog("WebSocket 异常: " + ex.getMessage());
    }

    @Override
    public void onStart() {
        started = true;
        emitLog("本地联动服务已启动: ws://127.0.0.1:" + getPort());
    }

    public boolean isPaired(WebSocket conn) {
        return conn != null && conn.isOpen() && clients.contains(conn);
    }

    public WebSocket getSinglePairedClient() {
        WebSocket[] paired = clients.toArray(WebSocket[]::new);
        return paired.length == 1 && isPaired(paired[0]) ? paired[0] : null;
    }

    public void broadcastCommand(String type, Object payloadObj) {
        for (WebSocket conn : clients) {
            sendTo(conn, type, payloadObj, null);
        }
    }

    public boolean sendTo(WebSocket conn, String type, Object payloadObj, String requestId) {
        return isPaired(conn) && sendMessage(conn, type, payloadObj, requestId);
    }

    private boolean sendMessage(WebSocket conn, String type, Object payloadObj, String requestId) {
        try {
            ObjectNode root = mapper.createObjectNode();
            root.put("type", type);
            if (requestId != null) root.put("requestId", requestId);
            if (payloadObj != null) {
                JsonNode payload = mapper.valueToTree(payloadObj);
                root.set("payload", payload);
            }
            conn.send(mapper.writeValueAsString(root));
            return true;
        } catch (Exception e) {
            emitLog("发送指令失败 [" + type + "]: " + e.getMessage());
            return false;
        }
    }

    private void notifyConnectionState() {
        if (connectionListener != null) {
            connectionListener.accept(!clients.isEmpty());
        }
    }

    private void emitLog(String msg) {
        if (logListener != null) {
            logListener.accept(msg);
        }
    }
}
