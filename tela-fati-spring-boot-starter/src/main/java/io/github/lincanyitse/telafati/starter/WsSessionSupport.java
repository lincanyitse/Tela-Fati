package io.github.lincanyitse.telafati.starter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/** Realtime 与 Xiaozhi 两个 WebSocket 端点共用的会话辅助工具：Bearer 鉴权、空 API Key 归一化与线程安全消息发送。 */
public final class WsSessionSupport {

    private static final Logger LOGGER = LoggerFactory.getLogger(WsSessionSupport.class);

    private WsSessionSupport() {}

    /**
     * 将 null 或空字符串形式的 apiKey 归一化为 {@code null}（表示不启用鉴权）。
     *
     * @param apiKey 原始密钥
     * @return 归一化后的密钥（{@code null} 或原值）
     */
    public static String normalizeApiKey(String apiKey) {
        return apiKey == null || apiKey.isEmpty() ? null : apiKey;
    }

    /**
     * 校验握手请求头 {@code Authorization: Bearer <apiKey>}。
     *
     * @param session WebSocket 会话
     * @param apiKey 已归一化的期望密钥（{@code null} 表示不鉴权，直接放行）
     * @return 鉴权通过返回 true
     */
    public static boolean isBearerAuthorized(WebSocketSession session, String apiKey) {
        if (apiKey == null) return true;
        String auth = session.getHandshakeHeaders().getFirst("Authorization");
        return ("Bearer " + apiKey).equals(auth);
    }

    /**
     * 在会话监视器上同步发送文本或二进制帧（{@link String} 或 {@code byte[]}）， 连接已关闭或发送异常时仅记录警告日志不抛出。
     *
     * @param session WebSocket 会话
     * @param payload 负载：{@code String} 发文本帧，{@code byte[]} 发二进制帧
     * @param label 日志标签（如 realtime / xiaozhi）
     */
    public static void sendQuietly(WebSocketSession session, Object payload, String label) {
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(
                            payload instanceof String s
                                    ? new TextMessage(s)
                                    : new BinaryMessage((byte[]) payload));
                }
            }
        } catch (Exception e) {
            LOGGER.warn("发送 {} 消息失败: {}", label, e.getMessage());
        }
    }
}
