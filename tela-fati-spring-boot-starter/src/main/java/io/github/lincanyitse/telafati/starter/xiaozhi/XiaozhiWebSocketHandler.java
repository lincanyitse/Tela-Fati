package io.github.lincanyitse.telafati.starter.xiaozhi;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.codec.OpusDecoder;
import io.github.lincanyitse.telafati.codec.OpusEncoder;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.PcmTtsEngine;
import io.github.lincanyitse.telafati.local.SherpaKeywordSpotter;
import io.github.lincanyitse.telafati.starter.ChatSession;
import io.github.lincanyitse.telafati.starter.EmotionResolver;
import io.github.lincanyitse.telafati.starter.EngineSessionGuard;
import io.github.lincanyitse.telafati.starter.TelaFatiPipeline;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.starter.VoicePipeline;
import io.github.lincanyitse.telafati.starter.WakeWordGate;
import io.github.lincanyitse.telafati.starter.WsSessionSupport;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

/**
 * xiaozhi-esp32 WebSocket 服务端（Opus 双向走自研 JNA+C wrapper，PCM 归一化走自研 MP3 解码 + libsoxr）：
 *
 * <ul>
 *   <li>manual：listen start/stop 语句边界直连 ASR → LLM → TTS；abort 立即取消。
 *   <li>auto：服务端 VAD 切句（半双工，打断依赖设备唤醒词 abort）。
 *   <li>realtime：服务端 VAD 全双工原生 barge-in，可选服务端 KWS 唤醒守门。
 * </ul>
 *
 * 下行统一输出配置采样率（默认 24kHz）Opus 帧（默认 60ms），专用发送线程按节奏下发并支持即时打断， 每个回答的 {@code tts start} 与 {@code tts
 * stop} 严格配对且不重复。
 */
public class XiaozhiWebSocketHandler extends AbstractWebSocketHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(XiaozhiWebSocketHandler.class);
    private static final String ATTR_CONN = "tela-xiaozhi-connection";
    private static final byte[] EOF = new byte[0];

    private final StreamingVadEngine vad;
    private final AsrEngine asr;
    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine ttsPcm;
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
        this.properties = properties;
        int downRate = properties.getCodec().getDownlinkSampleRate();
        this.ttsPcm = PcmTtsEngine.ensurePcm(tts, downRate);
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
            session.getAttributes().put(ATTR_CONN, new Connection(session));
            LOGGER.info(
                    "xiaozhi 会话建立: {} (Device-Id: {})",
                    session.getId(),
                    session.getHandshakeHeaders().getFirst("Device-Id"));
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
        XiaozhiProtocol.DeviceEvent event = XiaozhiProtocol.parseDeviceEvent(message.getPayload());
        if (event instanceof XiaozhiProtocol.DeviceEvent.Hello hello) {
            connection.onHello(hello);
        } else if (event instanceof XiaozhiProtocol.DeviceEvent.Listen listen) {
            connection.onListen(listen);
        } else if (event instanceof XiaozhiProtocol.DeviceEvent.Abort abort) {
            LOGGER.info("xiaozhi abort: {} ({})", abort.reason(), session.getId());
            connection.onAbort();
        } else {
            LOGGER.debug("忽略 xiaozhi 消息: {}", ((XiaozhiProtocol.DeviceEvent.Unknown) event).type());
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        Connection connection = (Connection) session.getAttributes().get(ATTR_CONN);
        if (connection == null) return;
        byte[] packet = new byte[message.getPayload().remaining()];
        message.getPayload().get(packet);
        connection.onAudioPacket(packet);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Connection connection = (Connection) session.getAttributes().remove(ATTR_CONN);
        if (connection != null) {
            connection.close();
            guard.release();
        }
        LOGGER.info("xiaozhi 会话结束: {} ({})", session.getId(), status);
    }

    private final class Connection {
        private enum Mode {
            MANUAL,
            AUTO,
            REALTIME
        }

        private final WebSocketSession session;
        private final String sessionId = "sess_" + UUID.randomUUID().toString().replace("-", "");
        private final ChatSession chat = new ChatSession(llm);
        private final TelaFatiPipeline textPipeline = new TelaFatiPipeline(llm, ttsPcm);
        private final SubmissionPublisher<byte[]> mic;
        private final ExecutorService micExecutor;
        private ByteArrayOutputStream manualBuffer = new ByteArrayOutputStream();
        private volatile Flow.Subscription vadPipelineSubscription;
        private final WakeWordGate wakeGate;

        private volatile OpusDecoder decoder;
        private volatile int uplinkRate;
        private volatile Mode mode = Mode.AUTO;
        private volatile boolean manualCollecting;
        private volatile boolean vadStarted;
        private volatile boolean responding;
        private volatile boolean closed;
        private volatile String lastUserText = "";
        private volatile DownlinkSession downlink;
        private volatile Flow.Subscription answerSubscription;

        Connection(WebSocketSession session) {
            this.session = session;
            TelaFatiProperties.Codec cc = properties.getCodec();
            this.uplinkRate = cc.getUplinkSampleRate();
            this.decoder = new OpusDecoder(uplinkRate, 1);
            this.micExecutor =
                    Executors.newSingleThreadExecutor(r -> {
                        Thread t = new Thread(r, "tela-xiaozhi-mic-" + session.getId());
                        t.setDaemon(true);
                        return t;
                    });
            this.mic = new SubmissionPublisher<>(micExecutor, 512);

            TelaFatiProperties.WakeWord ww = properties.getWakeWord();
            if (ww.getModelDir() != null && !ww.getModelDir().isEmpty()) {
                SherpaKeywordSpotter spotter =
                        new SherpaKeywordSpotter(
                                ww.getModelDir(),
                                ww.getKeywordsFile() != null && !ww.getKeywordsFile().isEmpty()
                                        ? ww.getKeywordsFile()
                                        : null,
                                uplinkRate);
                this.wakeGate =
                        new WakeWordGate(
                                spotter,
                                ww.getSessionTimeoutSeconds(),
                                hit -> LOGGER.info("xiaozhi 服务端唤醒: {} ({})", hit, session.getId()));
            } else {
                this.wakeGate = WakeWordGate.disabled();
            }
        }

        void sendText(String json) {
            WsSessionSupport.sendQuietly(session, json, "xiaozhi");
        }

        void onHello(XiaozhiProtocol.DeviceEvent.Hello hello) {
            TelaFatiProperties.Codec cc = properties.getCodec();
            // 下行按服务端配置或 hello 协商；保持默认使用 codec.downlink*（默认 24kHz/60ms），设备能自适应 hello.audio_params
            sendText(
                    XiaozhiProtocol.serverHello(
                            sessionId,
                            cc.getDownlinkSampleRate(),
                            cc.getDownlinkFrameDurationMs()));
            if (hello.sampleRate() > 0
                    && hello.sampleRate() != uplinkRate
                    && OpusEncoder.isOpusRate(hello.sampleRate())) {
                synchronized (this) {
                    try {
                        OpusDecoder next = new OpusDecoder(hello.sampleRate(), 1);
                        decoder.close();
                        decoder = next;
                        uplinkRate = hello.sampleRate();
                    } catch (Throwable t) {
                        LOGGER.warn(
                                "切换到设备上行采样率 {} 失败，保留 {}: {}",
                                hello.sampleRate(),
                                uplinkRate,
                                t.getMessage());
                    }
                }
            }
        }

        void onListen(XiaozhiProtocol.DeviceEvent.Listen listen) {
            if (closed) return;
            switch (listen.state()) {
                case "start", "detect" -> {
                    mode =
                            switch (listen.mode()) {
                                case "manual" -> Mode.MANUAL;
                                case "realtime" -> Mode.REALTIME;
                                default -> Mode.AUTO;
                            };
                    if (mode == Mode.MANUAL) {
                        manualCollecting = true;
                        manualBuffer = new ByteArrayOutputStream();
                    } else {
                        ensureVadPipeline();
                        if (mode == Mode.REALTIME) wakeGate.arm();
                    }
                }
                case "stop" -> {
                    if (manualCollecting) {
                        manualCollecting = false;
                        finishManualUtterance();
                    }
                }
                default -> LOGGER.debug("未知 listen state: {}", listen.state());
            }
        }

        void onAudioPacket(byte[] opusPacket) {
            if (closed || opusPacket == null || opusPacket.length == 0) return;
            final byte[] pcm;
            try {
                pcm = decoder.decodePacket(opusPacket);
            } catch (Throwable t) {
                LOGGER.warn("Opus 上行帧解码失败（丢弃）: {}", t.getMessage());
                return;
            }
            if (manualCollecting) {
                manualBuffer.write(pcm, 0, pcm.length);
            } else if (mode != Mode.MANUAL) {
                if (mode == Mode.REALTIME && !wakeGate.accept(pcm)) return;
                ensureVadPipeline();
                try {
                    mic.submit(pcm);
                } catch (IllegalStateException ignored) {
                }
            }
        }

        private void finishManualUtterance() {
            byte[] pcm = manualBuffer.toByteArray();
            manualBuffer = new ByteArrayOutputStream();
            int minBytes = uplinkRate * 2 / 10; // <100ms 忽略
            if (pcm.length < minBytes || closed) return;
            try {
                long durationMs = pcm.length / 2L * 1000 / uplinkRate;
                String text =
                        asr.transcribe(new SpeechSegment(pcm, uplinkRate, 0, durationMs)).strip();
                if (text.isEmpty() || closed) return;
                lastUserText = text;
                sendText(XiaozhiProtocol.stt(sessionId, text));
                wakeGate.setConversing(true);
                beginResponse();
                textPipeline.speak(text, chat).subscribe(new AudioForwarder());
            } catch (Throwable t) {
                LOGGER.warn("manual 语句处理失败: {}", t.getMessage());
                wakeGate.setConversing(false);
                endResponse();
                sendText(XiaozhiProtocol.tts(sessionId, "stop"));
            }
        }

        private synchronized void ensureVadPipeline() {
            if (vadStarted || closed) return;
            vadStarted = true;
            VoicePipeline voice = new VoicePipeline(vad, asr, llm, ttsPcm, chat);
            voice.listenAndRespond(
                            mic,
                            new VoicePipeline.Callbacks(
                                    text -> {
                                        lastUserText = text;
                                        wakeGate.touch();
                                        sendText(XiaozhiProtocol.stt(sessionId, text));
                                    },
                                    () -> {
                                        // 服务端 VAD 全双工 barge-in
                                        onBargeInInternal();
                                    },
                                    null,
                                    null,
                                    () -> {
                                        wakeGate.setConversing(true);
                                        beginResponse();
                                    },
                                    () -> {
                                        wakeGate.setConversing(false);
                                        endResponse();
                                    }))
                    .subscribe(
                            new Flow.Subscriber<>() {
                                @Override
                                public void onSubscribe(Flow.Subscription subscription) {
                                    vadPipelineSubscription = subscription;
                                    subscription.request(Long.MAX_VALUE);
                                }

                                @Override
                                public void onNext(byte[] chunk) {
                                    forwardPcm(chunk);
                                }

                                @Override
                                public void onError(Throwable throwable) {
                                    LOGGER.warn("xiaozhi VAD 管线错误: {}", throwable.toString());
                                    endResponse();
                                }

                                @Override
                                public void onComplete() {
                                    endResponse();
                                }
                            });
        }

        void onAbort() {
            onBargeInInternal();
        }

        private synchronized void onBargeInInternal() {
            Flow.Subscription prev = answerSubscription;
            answerSubscription = null;
            if (prev != null) prev.cancel();

            DownlinkSession dl = downlink;
            downlink = null;
            if (dl != null) {
                dl.abortAndSendTtsStopOnce();
            } else if (responding) {
                sendText(XiaozhiProtocol.tts(sessionId, "stop"));
            }
            responding = false;
        }

        private synchronized void beginResponse() {
            if (closed) return;
            DownlinkSession old = downlink;
            if (old != null) old.abortAndSendTtsStopOnce();
            responding = true;
            sendText(XiaozhiProtocol.llm(sessionId, emotionResolver.resolve(lastUserText)));
            sendText(XiaozhiProtocol.tts(sessionId, "start"));
            DownlinkSession next = new DownlinkSession();
            downlink = next;
            next.start();
        }

        private synchronized void endResponse() {
            responding = false;
            DownlinkSession dl = downlink;
            if (dl != null) {
                dl.finishInput();
            }
            answerSubscription = null;
        }

        private void forwardPcm(byte[] chunk) {
            if (chunk == null || chunk.length == 0) return;
            DownlinkSession dl = downlink;
            if (dl != null) dl.offerPcm(chunk);
        }

        private final class AudioForwarder implements Flow.Subscriber<byte[]> {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                Flow.Subscription previous = answerSubscription;
                if (previous != null) previous.cancel();
                answerSubscription = subscription;
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(byte[] chunk) {
                forwardPcm(chunk);
            }

            @Override
            public void onError(Throwable throwable) {
                LOGGER.warn("xiaozhi 回答流错误: {}", throwable.toString());
                endResponse();
                DownlinkSession dl = downlink;
                if (dl != null) {
                    synchronized (XiaozhiWebSocketHandler.Connection.this) {
                        downlink = null;
                    }
                    dl.abortAndSendTtsStopOnce();
                }
            }

            @Override
            public void onComplete() {
                endResponse();
            }
        }

        /**
         * 单次回答的下行 Opus 编码 + 节奏发送器：独立编码器实例、独立守护线程、EOF 标记冲刷补零末帧、 {@code tts stop} 通过 AtomicBoolean
         * 保证与本次 {@code tts start} 严格配对一次。
         */
        private final class DownlinkSession {
            private final LinkedBlockingQueue<byte[]> pcmQueue = new LinkedBlockingQueue<>();
            private final AtomicBoolean stopSent = new AtomicBoolean(false);
            private final AtomicBoolean aborted = new AtomicBoolean(false);
            private volatile Thread thread;

            void start() {
                Thread t = new Thread(this::loop, "tela-xiaozhi-dl-" + session.getId());
                t.setDaemon(true);
                thread = t;
                t.start();
            }

            void offerPcm(byte[] pcm) {
                if (!aborted.get() && !closed) pcmQueue.offer(pcm);
            }

            void finishInput() {
                pcmQueue.offer(EOF);
            }

            void abortAndSendTtsStopOnce() {
                aborted.set(true);
                pcmQueue.clear();
                Thread t = thread;
                if (t != null) t.interrupt();
                sendTtsStopOnce();
            }

            private void sendTtsStopOnce() {
                if (stopSent.compareAndSet(false, true)) {
                    sendText(XiaozhiProtocol.tts(sessionId, "stop"));
                }
            }

            private void loop() {
                TelaFatiProperties.Codec cc = properties.getCodec();
                int rate = cc.getDownlinkSampleRate();
                int frameMs = cc.getDownlinkFrameDurationMs();
                long paceNanos = Math.max(1L, cc.getPacingMs()) * 1_000_000L;

                try (OpusEncoder encoder =
                        new OpusEncoder(rate, 1, cc.getDownlinkBitrate(), frameMs)) {
                    int frameBytes = encoder.frameBytes();
                    byte[] pending = new byte[0];
                    boolean sawEof = false;

                    while (!aborted.get() && !closed) {
                        byte[] chunk;
                        try {
                            chunk =
                                    pending.length >= frameBytes
                                            ? pcmQueue.poll()
                                            : pcmQueue.poll(200, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            if (aborted.get() || closed) break;
                            continue;
                        }

                        if (chunk == EOF) {
                            sawEof = true;
                            break;
                        }
                        if (chunk != null && chunk.length > 0) {
                            pending =
                                    pending.length == 0 ? chunk : PcmFrames.concat(pending, chunk);
                        }
                        if (aborted.get() || closed) break;

                        int offset = 0;
                        while (pending.length - offset >= frameBytes && !aborted.get() && !closed) {
                            byte[] frame = Arrays.copyOfRange(pending, offset, offset + frameBytes);
                            sendOpusFrame(encoder, frame);
                            offset += frameBytes;
                            if (paceNanos > 0) LockSupport.parkNanos(paceNanos);
                            if (Thread.interrupted() && (aborted.get() || closed)) break;
                        }
                        pending =
                                offset == 0
                                        ? pending
                                        : offset < pending.length
                                                ? Arrays.copyOfRange(
                                                        pending, offset, pending.length)
                                                : new byte[0];
                    }

                    if (sawEof && !aborted.get() && !closed) {
                        if (pending.length >= 2) {
                            byte[] frame = Arrays.copyOf(pending, frameBytes);
                            sendOpusFrame(encoder, frame);
                        }
                        sendTtsStopOnce();
                    }
                } catch (Throwable t) {
                    if (!aborted.get() && !closed) {
                        LOGGER.warn("xiaozhi 下行编码线程异常: {}", t.getMessage());
                        sendTtsStopOnce();
                    }
                } finally {
                    synchronized (Connection.this) {
                        if (downlink == this) downlink = null;
                    }
                }
            }

            private void sendOpusFrame(OpusEncoder encoder, byte[] pcmFrame) {
                if (aborted.get() || closed) return;
                byte[] packet = encoder.encodeFrame(pcmFrame);
                WsSessionSupport.sendQuietly(session, packet, "xiaozhi");
            }
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            try {
                mic.close();
            } catch (Throwable ignored) {
            }
            Flow.Subscription ans = answerSubscription;
            if (ans != null) ans.cancel();
            Flow.Subscription vadSub = vadPipelineSubscription;
            if (vadSub != null) vadSub.cancel();
            DownlinkSession dl = downlink;
            if (dl != null) dl.abortAndSendTtsStopOnce();
            decoder.close();
            wakeGate.close();
            micExecutor.shutdownNow();
        }
    }
}
