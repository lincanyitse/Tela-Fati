package io.github.lincanyitse.telafati.starter.realtime;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.codec.AudioResampler;
import io.github.lincanyitse.telafati.codec.ResampleBackend;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.PcmTtsEngine;
import io.github.lincanyitse.telafati.starter.ChatSession;
import io.github.lincanyitse.telafati.starter.EngineSessionGuard;
import io.github.lincanyitse.telafati.starter.VoicePipeline;
import io.github.lincanyitse.telafati.starter.WsSessionSupport;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * OpenAI Realtime 兼容 WebSocket 端点（{@code /v1/realtime}）。 一条连接 = 一条本地双工会话：上行 24kHz PCM16 经有状态
 * libsoxr 重采样至 16kHz 送 VAD/ASR； 下行统一输出 24kHz PCM16（若 TTS 是 Edge TTS MP3 或其他采样率 PCM，经 {@link
 * PcmTtsEngine} 自研 MP3 解码 + libsoxr 自动适配）。
 */
public class RealtimeWebSocketHandler extends TextWebSocketHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(RealtimeWebSocketHandler.class);
    private static final String ATTR_CONN = "tela-realtime-connection";

    /** 协议固定采样率（Hz）：上行入站与下行出站的 Realtime 音频均按 24kHz。 */
    public static final int PROTOCOL_RATE = 24000;

    /** 引擎采样率（Hz）：送 VAD/ASR 的内部采样率。 */
    public static final int ENGINE_RATE = 16000;

    private final StreamingVadEngine vad;
    private final AsrEngine asr;
    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine ttsPcm;
    private final String apiKey;
    private final String modelName;
    private final EngineSessionGuard guard;
    private final ResampleBackend resampleBackend;

    /**
     * 创建处理器（兼容旧签名），重采样后端取 {@code ResampleBackend.AUTO}。
     *
     * <p>注意：{@code ttsSampleRate} 参数当前未被使用——内部经 {@code PcmTtsEngine.ensurePcm} 始终对齐协议固定 {@link
     * #PROTOCOL_RATE}（24kHz），保留仅为兼容旧调用方。
     *
     * @param vad 流式 VAD 引擎
     * @param asr ASR 引擎
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     * @param ttsSampleRate TTS 采样率提示，当前不生效（内部固定 24kHz）
     * @param apiKey Bearer 鉴权密钥（空表示不鉴权）
     * @param modelName session.created 下发的模型名
     * @param guard 引擎会话守卫（并发上限）
     */
    public RealtimeWebSocketHandler(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            int ttsSampleRate,
            String apiKey,
            String modelName,
            EngineSessionGuard guard) {
        this(vad, asr, llm, tts, apiKey, modelName, guard, ResampleBackend.AUTO);
    }

    /**
     * 创建处理器。
     *
     * @param vad 流式 VAD 引擎
     * @param asr ASR 引擎
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎（任意编码输出，经 {@code PcmTtsEngine} 归一化为 24kHz PCM）
     * @param apiKey Bearer 鉴权密钥（空表示不鉴权）
     * @param modelName session.created 下发的模型名
     * @param guard 引擎会话守卫（并发上限）
     * @param resampleBackend 重采样后端（{@code null} 取 AUTO）
     */
    public RealtimeWebSocketHandler(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            String apiKey,
            String modelName,
            EngineSessionGuard guard,
            ResampleBackend resampleBackend) {
        this.vad = vad;
        this.asr = asr;
        this.llm = llm;
        this.ttsPcm = PcmTtsEngine.ensurePcm(tts, PROTOCOL_RATE);
        this.apiKey = WsSessionSupport.normalizeApiKey(apiKey);
        this.modelName = modelName == null ? "tela-fati" : modelName;
        this.guard = guard;
        this.resampleBackend = resampleBackend == null ? ResampleBackend.AUTO : resampleBackend;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        if (!WsSessionSupport.isBearerAuthorized(session, apiKey)) {
            send(session, RealtimeServerProtocol.error("invalid_api_key", "Authorization 校验失败"));
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        if (!guard.tryAcquire()) {
            send(session, RealtimeServerProtocol.error("server_busy", "当前会话数已达上限，请稍后重试"));
            session.close(CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        try {
            Connection connection = new Connection(session);
            session.getAttributes().put(ATTR_CONN, connection);
            connection.start();
            send(session, RealtimeServerProtocol.sessionCreated(connection.sessionId, modelName));
            LOGGER.info("realtime 会话建立: {}", session.getId());
        } catch (Throwable t) {
            session.getAttributes().remove(ATTR_CONN);
            guard.release();
            throw t;
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        Connection connection = (Connection) session.getAttributes().get(ATTR_CONN);
        if (connection == null) return;
        RealtimeServerProtocol.ClientEvent event =
                RealtimeServerProtocol.parseClientEvent(message.getPayload());
        if (event instanceof RealtimeServerProtocol.ClientEvent.SessionUpdate update) {
            if (update.instructions() != null)
                connection.chat.setSystemPrompt(update.instructions());
            connection.sendEvent(RealtimeServerProtocol.sessionUpdated(connection.sessionId));
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.AudioAppend append) {
            connection.onAudio(append.pcm24k());
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.ResponseCancel) {
            connection.finishResponse("cancelled");
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.Unknown unknown) {
            LOGGER.debug("忽略未识别 realtime 事件: {}", unknown.type());
            connection.sendEvent(
                    RealtimeServerProtocol.error("unknown_event", "未识别事件: " + unknown.type()));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Connection connection = (Connection) session.getAttributes().remove(ATTR_CONN);
        if (connection != null) {
            connection.close();
            guard.release();
        }
        LOGGER.info("realtime 会话结束: {} ({})", session.getId(), status);
    }

    private static void send(WebSocketSession session, String json) {
        WsSessionSupport.sendQuietly(session, json, "realtime");
    }

    private final class Connection {
        final String sessionId = RealtimeServerProtocol.newId("sess");
        final ChatSession chat = new ChatSession(llm);
        private final WebSocketSession session;
        private final ExecutorService micExecutor;
        private final SubmissionPublisher<byte[]> mic;
        private final AudioResampler resampler;
        private volatile String currentResponseId;
        private volatile Flow.Subscription downstream;
        private volatile boolean closed;
        private int oddByte = -1;

        Connection(WebSocketSession session) {
            this.session = session;
            this.micExecutor =
                    Executors.newSingleThreadExecutor(r -> {
                        Thread t = new Thread(r, "tela-realtime-mic-" + session.getId());
                        t.setDaemon(true);
                        return t;
                    });
            this.mic = new SubmissionPublisher<>(micExecutor, 512);
            this.resampler = new AudioResampler(PROTOCOL_RATE, ENGINE_RATE, 1, resampleBackend, -1);
        }

        void start() {
            VoicePipeline voice = new VoicePipeline(vad, asr, llm, ttsPcm, chat);
            voice.listenAndRespond(
                            mic,
                            new VoicePipeline.Callbacks(
                                    text ->
                                            sendEvent(
                                                    RealtimeServerProtocol.transcriptionCompleted(
                                                            text)),
                                    () -> finishResponse("cancelled"),
                                    () -> sendEvent(RealtimeServerProtocol.speechStarted()),
                                    () -> sendEvent(RealtimeServerProtocol.speechStopped()),
                                    () -> {
                                        if (closed) return;
                                        currentResponseId = RealtimeServerProtocol.newId("resp");
                                        sendEvent(
                                                RealtimeServerProtocol.responseCreated(
                                                        currentResponseId));
                                    },
                                    () -> finishResponse("completed")))
                    .subscribe(
                            new Flow.Subscriber<>() {
                                @Override
                                public void onSubscribe(Flow.Subscription subscription) {
                                    downstream = subscription;
                                    subscription.request(Long.MAX_VALUE);
                                }

                                @Override
                                public void onNext(byte[] chunk) {
                                    String responseId = currentResponseId;
                                    if (responseId != null
                                            && !closed
                                            && chunk != null
                                            && chunk.length > 0) {
                                        sendEvent(
                                                RealtimeServerProtocol.audioDelta(
                                                        responseId, chunk));
                                    }
                                }

                                @Override
                                public void onError(Throwable throwable) {
                                    if (!closed) {
                                        LOGGER.warn("realtime 管线错误: {}", throwable.toString());
                                        sendEvent(
                                                RealtimeServerProtocol.error(
                                                        "pipeline_error",
                                                        String.valueOf(throwable.getMessage())));
                                    }
                                }

                                @Override
                                public void onComplete() {
                                    LOGGER.info("realtime 管线完成: {}", session.getId());
                                }
                            });
        }

        void sendEvent(String json) {
            send(session, json);
        }

        synchronized void finishResponse(String status) {
            String id = currentResponseId;
            if (id != null) {
                currentResponseId = null;
                sendEvent(RealtimeServerProtocol.responseDone(id, status));
            }
        }

        synchronized void onAudio(byte[] pcm24k) {
            if (closed) return;
            if (pcm24k == null || pcm24k.length == 0) return;
            try {
                byte[] data = pcm24k;
                if (oddByte >= 0) {
                    byte[] merged = new byte[pcm24k.length + 1];
                    merged[0] = (byte) oddByte;
                    System.arraycopy(pcm24k, 0, merged, 1, pcm24k.length);
                    data = merged;
                    oddByte = -1;
                }
                if ((data.length & 1) != 0) {
                    oddByte = data[data.length - 1] & 0xFF;
                    data = Arrays.copyOf(data, data.length - 1);
                }
                if (data.length == 0) return;
                byte[] pcm16k = resampler.process(data);
                if (pcm16k.length > 0 && !closed) mic.submit(pcm16k);
            } catch (IllegalStateException closedPublisher) {
                // 连接关闭期间迟到音频忽略
            } catch (Throwable t) {
                LOGGER.warn("realtime 输入音频重采样失败: {}", t.getMessage());
            }
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            currentResponseId = null;
            try {
                mic.close();
            } catch (Throwable ignored) {
            }
            Flow.Subscription s = downstream;
            if (s != null) s.cancel();
            resampler.close();
            micExecutor.shutdownNow();
        }
    }
}
