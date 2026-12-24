package io.github.lincanyitse.telafati.starter.xiaozhi;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.starter.EmotionResolver;
import io.github.lincanyitse.telafati.starter.EngineSessionGuard;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.starter.WsSessionSupport;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

/**
 * xiaozhi-esp32 WebSocket 服务端适配器（端点 {@code /xiaozhi/v1/}）。 支持 v1 裸 Opus、v2（16 字节大端头）与 v3（4
 * 字节头）二进制帧， 版本按显式 {@code hello.version}（1/2/3）优先、握手头 {@code Protocol-Version} 其次、默认 1 协商。
 * 具体语音对话状态机委托 {@link XiaozhiSession}，与 MQTT+UDP 传输共用。
 */
public class XiaozhiWebSocketHandler extends AbstractWebSocketHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(XiaozhiWebSocketHandler.class);
    private static final String ATTR_SESSION = "tela-xiaozhi-session";

    private final StreamingVadEngine vad;
    private final AsrEngine asr;
    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine tts;
    private final TelaFatiProperties properties;
    private final String apiKey;
    private final EngineSessionGuard guard;
    private final EmotionResolver emotionResolver;

    /**
     * 创建处理器：按 {@code codec} 配置归一化下行 PCM/Opus 参数，按 {@code xiaozhi.api-key} 鉴权。
     *
     * @param vad 流式 VAD 引擎
     * @param asr ASR 引擎
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎（任意编码输出，经 {@code PcmTtsEngine} 归一化）
     * @param properties 配置属性（codec / xiaozhi / wake-word）
     * @param guard 引擎会话守卫（并发上限）
     * @param emotionResolver 情感解析器（{@code null} 用关键词启发式默认实现）
     */
    public XiaozhiWebSocketHandler(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            TelaFatiProperties properties,
            EngineSessionGuard guard,
            EmotionResolver emotionResolver) {
        this.vad = vad;
        this.asr = asr;
        this.llm = llm;
        this.tts = tts;
        this.properties = properties;
        this.apiKey = WsSessionSupport.normalizeApiKey(properties.getXiaozhi().getApiKey());
        this.guard = guard;
        this.emotionResolver =
                emotionResolver == null ? EmotionResolver.keywordHeuristic() : emotionResolver;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        if (!WsSessionSupport.isBearerAuthorized(session, apiKey)) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        if (!guard.tryAcquire()) {
            LOGGER.warn("xiaozhi 会话被拒（会话数已满）: {}", session.getId());
            session.close(CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        try {
            int initialVersion =
                    parseHeaderVersion(session.getHandshakeHeaders().getFirst("Protocol-Version"));
            TelaFatiProperties.Codec cc = properties.getCodec();
            XiaozhiSession core =
                    new XiaozhiSession(
                            vad,
                            asr,
                            llm,
                            tts,
                            properties,
                            emotionResolver,
                            "ws:" + session.getId(),
                            initialVersion,
                            (sessId, ver) ->
                                    XiaozhiProtocol.serverHello(
                                            sessId,
                                            cc.getDownlinkSampleRate(),
                                            cc.getDownlinkFrameDurationMs(),
                                            ver),
                            new XiaozhiSession.Output() {
                                @Override
                                public void sendText(String json) {
                                    WsSessionSupport.sendQuietly(session, json, "xiaozhi");
                                }

                                @Override
                                public void sendAudio(
                                        byte[] opusPacket, int timestampMs, int binaryVersion) {
                                    byte[] frame =
                                            XiaozhiBinaryCodec.encodeAudio(
                                                    binaryVersion, opusPacket, timestampMs);
                                    WsSessionSupport.sendQuietly(session, frame, "xiaozhi");
                                }

                                @Override
                                public void onPeerGoodbye() {
                                    try {
                                        session.close(CloseStatus.NORMAL);
                                    } catch (IOException e) {
                                        LOGGER.debug(
                                                "xiaozhi goodbye 关闭连接忽略异常: {}", e.getMessage());
                                    }
                                }
                            });
            session.getAttributes().put(ATTR_SESSION, core);
            LOGGER.info(
                    "xiaozhi 会话建立: {} (Device-Id: {}, binaryVersion: {})",
                    session.getId(),
                    session.getHandshakeHeaders().getFirst("Device-Id"),
                    initialVersion);
        } catch (Throwable t) {
            session.getAttributes().remove(ATTR_SESSION);
            guard.release();
            throw t;
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        XiaozhiSession core = (XiaozhiSession) session.getAttributes().get(ATTR_SESSION);
        if (core != null) core.onText(message.getPayload());
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        XiaozhiSession core = (XiaozhiSession) session.getAttributes().get(ATTR_SESSION);
        if (core == null) return;
        ByteBuffer payload = message.getPayload();
        byte[] bytes = new byte[payload.remaining()];
        payload.get(bytes);
        core.onBinary(bytes);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        XiaozhiSession core = (XiaozhiSession) session.getAttributes().remove(ATTR_SESSION);
        if (core != null) {
            core.close();
            guard.release();
        }
        LOGGER.info("xiaozhi 会话结束: {} ({})", session.getId(), status);
    }

    private static int parseHeaderVersion(String headerValue) {
        if (headerValue == null) return 1;
        String s = headerValue.strip();
        return "2".equals(s) ? 2 : "3".equals(s) ? 3 : 1;
    }
}
