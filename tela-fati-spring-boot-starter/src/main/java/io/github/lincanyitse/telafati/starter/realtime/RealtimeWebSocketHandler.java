package io.github.lincanyitse.telafati.starter.realtime;

import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.PcmResampler;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.starter.ChatSession;
import io.github.lincanyitse.telafati.starter.VoicePipeline;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenAI Realtime API 兼容端点：一条 WS 连接 = 一条本地
 * {@link VoicePipeline} 双工会话。音频 24kHz(协议) ↔ 16kHz(VAD/ASR)
 * ↔ TTS 原生采样率，双向重采样。v1 单并发会话。
 */
public class RealtimeWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(RealtimeWebSocketHandler.class);
    private static final int PROTOCOL_RATE = 24000;
    private static final int ENGINE_RATE = 16000;

    private final StreamingVadEngine vad;
    private final io.github.lincanyitse.telafati.asr.AsrEngine asr;
    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine tts;
    private final int ttsSampleRate;
    private final String apiKey;
    private final String modelName;
    private final AtomicBoolean sessionActive = new AtomicBoolean(false);

    public RealtimeWebSocketHandler(StreamingVadEngine vad,
                                    io.github.lincanyitse.telafati.asr.AsrEngine asr,
                                    StreamingLlmEngine llm, StreamingTtsEngine tts,
                                    int ttsSampleRate, String apiKey, String modelName) {
        this.vad = vad;
        this.asr = asr;
        this.llm = llm;
        this.tts = tts;
        this.ttsSampleRate = ttsSampleRate;
        this.apiKey = apiKey;
        this.modelName = modelName;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        if (apiKey != null && !apiKey.isEmpty()) {
            String auth = session.getHandshakeHeaders().getFirst("Authorization");
            if (!("Bearer " + apiKey).equals(auth)) {
                send(session, RealtimeServerProtocol.error("invalid_api_key", "Authorization 校验失败"));
                session.close(CloseStatus.POLICY_VIOLATION);
                return;
            }
        }
        if (!sessionActive.compareAndSet(false, true)) {
            send(session, RealtimeServerProtocol.error("server_busy",
                    "v1 仅支持单并发会话,请稍后重试"));
            session.close(CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        Connection connection = new Connection(session);
        session.getAttributes().put("tela-connection", connection);
        send(session, RealtimeServerProtocol.sessionCreated(
                RealtimeServerProtocol.newId("sess"), modelName));
        log.info("realtime 会话建立: {}", session.getId());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        Connection connection = (Connection) session.getAttributes().get("tela-connection");
        if (connection == null) {
            return;
        }
        RealtimeServerProtocol.ClientEvent event =
                RealtimeServerProtocol.parseClientEvent(message.getPayload());
        if (event instanceof RealtimeServerProtocol.ClientEvent.SessionUpdate update) {
            connection.instructions = update.instructions();
            send(session, RealtimeServerProtocol.sessionUpdated(connection.sessionId));
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.AudioAppend append) {
            connection.onAudio(append.pcm24k());
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.ResponseCancel) {
            String responseId = connection.currentResponseId == null
                    ? RealtimeServerProtocol.newId("resp") : connection.currentResponseId;
            send(session, RealtimeServerProtocol.responseDone(responseId, "cancelled"));
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.Unknown unknown) {
            log.debug("忽略未识别事件: {}", unknown.type());
            send(session, RealtimeServerProtocol.error("unknown_event",
                    "未识别事件: " + unknown.type()));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Connection connection = (Connection) session.getAttributes().get("tela-connection");
        if (connection != null) {
            connection.close();
        }
        sessionActive.set(false);
        log.info("realtime 会话结束: {} ({})", session.getId(), status);
    }

    private void send(WebSocketSession session, String json) {
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(json));
                }
            }
        } catch (Exception e) {
            log.warn("发送 realtime 事件失败: {}", e.getMessage());
        }
    }

    /** 单条连接的状态与管线。 */
    private final class Connection {

        private final WebSocketSession session;
        private final String sessionId = RealtimeServerProtocol.newId("sess");
        private final SubmissionPublisher<byte[]> mic = new SubmissionPublisher<>();
        private volatile String instructions;
        private volatile String currentResponseId;
        private volatile boolean pipelineStarted;
        private volatile Flow.Subscription downstream;
        private byte[] pendingPcm24k = new byte[0];

        Connection(WebSocketSession session) {
            this.session = session;
        }

        /** 首帧音频到达时按当前 instructions 建管线(session.update 应在此之前)。 */
        private synchronized void ensurePipeline() {
            if (pipelineStarted) {
                return;
            }
            pipelineStarted = true;
            ChatSession chat = instructions == null || instructions.isEmpty()
                    ? new ChatSession(llm)
                    : new ChatSession(llm, instructions, ChatSession.DEFAULT_MAX_HISTORY_TURNS);
            VoicePipeline voice = new VoicePipeline(vad, asr, llm, tts, chat);
            voice.listenAndRespond(mic, new VoicePipeline.Callbacks(
                    text -> send(session, RealtimeServerProtocol.transcriptionCompleted(text)),
                    () -> {
                        String responseId = currentResponseId;
                        if (responseId != null) {
                            send(session, RealtimeServerProtocol.responseDone(responseId, "cancelled"));
                            currentResponseId = null;
                        }
                    },
                    () -> send(session, RealtimeServerProtocol.speechStarted()),
                    () -> send(session, RealtimeServerProtocol.speechStopped()),
                    () -> {
                        currentResponseId = RealtimeServerProtocol.newId("resp");
                        send(session, RealtimeServerProtocol.responseCreated(currentResponseId));
                    },
                    () -> {
                        String responseId = currentResponseId;
                        if (responseId != null) {
                            send(session, RealtimeServerProtocol.responseDone(responseId, "completed"));
                            currentResponseId = null;
                        }
                    }))
                    .subscribe(new Flow.Subscriber<>() {
                        @Override
                        public void onSubscribe(Flow.Subscription subscription) {
                            downstream = subscription;
                            subscription.request(Long.MAX_VALUE);
                        }

                        @Override
                        public void onNext(byte[] chunk) {
                            String responseId = currentResponseId;
                            if (responseId == null) {
                                return;
                            }
                            byte[] pcm24k = PcmResampler.resample(chunk, ttsSampleRate, PROTOCOL_RATE);
                            send(session, RealtimeServerProtocol.audioDelta(responseId, pcm24k));
                        }

                        @Override
                        public void onError(Throwable throwable) {
                            log.warn("realtime 管线错误", throwable);
                            send(session, RealtimeServerProtocol.error("pipeline_error",
                                    String.valueOf(throwable.getMessage())));
                        }

                        @Override
                        public void onComplete() {
                            log.info("realtime 管线结束");
                        }
                    });
        }

        /** 24kHz 追加音频 → 16kHz → 20ms 帧推入 VAD(跨包余量缓存)。 */
        synchronized void onAudio(byte[] pcm24k) {
            ensurePipeline();
            byte[] merged = pendingPcm24k.length == 0 ? pcm24k
                    : concat(pendingPcm24k, pcm24k);
            // 24kHz 20ms = 960B,须成帧重采样避免采样错位
            List<byte[]> frames24k = PcmFrames.split(merged, 960);
            int consumed = frames24k.size() * 960;
            pendingPcm24k = new byte[merged.length - consumed];
            System.arraycopy(merged, consumed, pendingPcm24k, 0, pendingPcm24k.length);
            for (byte[] frame24k : frames24k) {
                mic.submit(PcmResampler.resample(frame24k, PROTOCOL_RATE, ENGINE_RATE));
            }
        }

        void close() {
            mic.close();
            Flow.Subscription subscription = downstream;
            if (subscription != null) {
                subscription.cancel();
            }
        }

        private byte[] concat(byte[] a, byte[] b) {
            byte[] out = new byte[a.length + b.length];
            System.arraycopy(a, 0, out, 0, a.length);
            System.arraycopy(b, 0, out, a.length, b.length);
            return out;
        }
    }
}
