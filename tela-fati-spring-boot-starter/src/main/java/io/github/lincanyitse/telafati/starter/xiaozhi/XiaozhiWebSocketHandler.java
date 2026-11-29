package io.github.lincanyitse.telafati.starter.xiaozhi;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.PcmResampler;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.codec.OpusDecoder;
import io.github.lincanyitse.telafati.codec.OpusEncoder;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.SherpaKeywordSpotter;
import io.github.lincanyitse.telafati.starter.ChatSession;
import io.github.lincanyitse.telafati.starter.EngineSessionGuard;
import io.github.lincanyitse.telafati.starter.TelaFatiPipeline;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.starter.VoicePipeline;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;

/**
 * xiaozhi-esp32 WebSocket 协议端点（依据官方 docs/websocket_zh.md）。
 * 一条连接 = 一条本地语音会话：
 * manual 模式按 listen start/stop 语句边界直连 ASR→LLM→TTS（abort 可取消）；
 * auto/realtime 模式走 {@link VoicePipeline} 双工（服务端 VAD 切句,
 * realtime 全双工下播放期 VAD barge-in 原生生效）。
 * 上行 Opus 16kHz 解码,下行 TTS 重采样 24kHz 后 Opus 60ms 帧按节奏下发。
 */
public class XiaozhiWebSocketHandler extends AbstractWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(XiaozhiWebSocketHandler.class);
    private static final int DEVICE_RATE = 16000;
    private static final int DOWNLINK_RATE = 24000;
    private static final int DOWNLINK_FRAME_MS = 60;
    /** 略小于帧时长,保持播放缓冲领先又不溢出 */
    private static final long PACING_MS = 55;
    /** manual 模式过短语句(<100ms)忽略 */
    private static final int MIN_UTTERANCE_BYTES = DEVICE_RATE * 2 / 10;

    private final StreamingVadEngine vad;
    private final AsrEngine asr;
    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine tts;
    private final int ttsSampleRate;
    private final String apiKey;
    private final EngineSessionGuard guard;
    private final TelaFatiProperties.WakeWord wakeWord;

    public XiaozhiWebSocketHandler(StreamingVadEngine vad, AsrEngine asr,
                                   StreamingLlmEngine llm, StreamingTtsEngine tts,
                                   int ttsSampleRate, String apiKey,
                                   TelaFatiProperties.WakeWord wakeWord, EngineSessionGuard guard) {
        this.vad = vad;
        this.asr = asr;
        this.llm = llm;
        this.tts = tts;
        this.ttsSampleRate = ttsSampleRate;
        this.apiKey = apiKey;
        this.wakeWord = wakeWord;
        this.guard = guard;
    }

    private boolean wakeWordEnabled() {
        return wakeWord != null && wakeWord.getModelDir() != null && !wakeWord.getModelDir().isEmpty();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        if (apiKey != null && !apiKey.isEmpty()) {
            String auth = session.getHandshakeHeaders().getFirst("Authorization");
            if (!("Bearer " + apiKey).equals(auth)) {
                session.close(CloseStatus.POLICY_VIOLATION);
                return;
            }
        }
        if (!guard.tryAcquire()) {
            log.warn("xiaozhi 会话被拒(已有会话占用引擎): {}", session.getId());
            session.close(CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        session.getAttributes().put("tela-xiaozhi", new Connection(session));
        log.info("xiaozhi 会话建立: {} (Device-Id: {})", session.getId(),
                session.getHandshakeHeaders().getFirst("Device-Id"));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        Connection connection = (Connection) session.getAttributes().get("tela-xiaozhi");
        if (connection == null) {
            return;
        }
        XiaozhiProtocol.DeviceEvent event = XiaozhiProtocol.parseDeviceEvent(message.getPayload());
        if (event instanceof XiaozhiProtocol.DeviceEvent.Hello) {
            connection.sendText(XiaozhiProtocol.serverHello(connection.sessionId));
        } else if (event instanceof XiaozhiProtocol.DeviceEvent.Listen listen) {
            connection.onListen(listen);
        } else if (event instanceof XiaozhiProtocol.DeviceEvent.Abort abort) {
            log.info("xiaozhi abort: {}", abort.reason());
            connection.onAbort();
        } else if (event instanceof XiaozhiProtocol.DeviceEvent.Unknown unknown) {
            log.debug("忽略 xiaozhi 消息: {}", unknown.type());
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        Connection connection = (Connection) session.getAttributes().get("tela-xiaozhi");
        if (connection == null) {
            return;
        }
        byte[] packet = new byte[message.getPayload().remaining()];
        message.getPayload().get(packet);
        connection.onAudioPacket(packet);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Connection connection = (Connection) session.getAttributes().get("tela-xiaozhi");
        if (connection != null) {
            connection.close();
            guard.release();
        }
        log.info("xiaozhi 会话结束: {} ({})", session.getId(), status);
    }

    private void send(WebSocketSession session, Object message) {
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(message instanceof String text
                            ? new TextMessage(text) : new BinaryMessage((byte[]) message));
                }
            }
        } catch (Exception e) {
            log.warn("发送 xiaozhi 消息失败: {}", e.getMessage());
        }
    }

    /** 单条连接的状态与管线。 */
    private final class Connection {

        private final WebSocketSession session;
        private final String sessionId = "sess_" + java.util.UUID.randomUUID()
                .toString().replace("-", "");
        private final ChatSession chat = new ChatSession(llm);
        private final TelaFatiPipeline textPipeline = new TelaFatiPipeline(llm, tts);
        private final OpusDecoder decoder = new OpusDecoder(DEVICE_RATE, 1);
        private final ExecutorService micExecutor = daemonExecutor("mic");
        private final ExecutorService senderExecutor = daemonExecutor("sender");
        private final SubmissionPublisher<byte[]> mic = new SubmissionPublisher<>(micExecutor, 512);
        private final ByteArrayOutputStream manualBuffer = new ByteArrayOutputStream();

        private volatile boolean manualMode;
        private volatile boolean realtimeMode;
        private volatile boolean manualCollecting;
        private volatile boolean vadStarted;
        private final SherpaKeywordSpotter spotter;
        private final java.util.concurrent.ScheduledExecutorService watchdog;
        private volatile boolean awaitingWake;
        private volatile long lastDialogActivity;
        private volatile boolean responding;
        private volatile boolean aborted;
        private volatile String lastUserText = "";
        private volatile SubmissionPublisher<byte[]> pcmOut;
        private Flow.Subscription vadDownstream;
        private Flow.Subscription manualSpeak;

        Connection(WebSocketSession session) {
            this.session = session;
            if (wakeWordEnabled()) {
                this.spotter = new SherpaKeywordSpotter(
                        wakeWord.getModelDir(),
                        wakeWord.getKeywordsFile().isEmpty() ? null : wakeWord.getKeywordsFile(),
                        DEVICE_RATE);
                this.watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "tela-xiaozhi-watchdog-" + session.getId());
                    thread.setDaemon(true);
                    return thread;
                });
                this.watchdog.scheduleAtFixedRate(this::checkWakeTimeout, 2, 2,
                        java.util.concurrent.TimeUnit.SECONDS);
            } else {
                this.spotter = null;
                this.watchdog = null;
            }
        }

        /** 对话静默超时 → 回待唤醒(realtime + 唤醒词启用时)。 */
        private void checkWakeTimeout() {
            if (!awaitingWake && !responding && realtimeMode && spotter != null
                    && System.currentTimeMillis() - lastDialogActivity
                    > wakeWord.getSessionTimeoutSeconds() * 1000L) {
                awaitingWake = true;
                spotter.reset();
                log.info("xiaozhi 静默超时,回待唤醒: {}", session.getId());
            }
        }

        private ExecutorService daemonExecutor(String name) {
            return Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "tela-xiaozhi-" + name + "-" + session.getId());
                thread.setDaemon(true);
                return thread;
            });
        }

        void sendText(String json) {
            send(session, json);
        }

        void onListen(XiaozhiProtocol.DeviceEvent.Listen listen) {
            switch (listen.state()) {
                case "start", "detect" -> {
                    manualMode = "manual".equals(listen.mode());
                    realtimeMode = "realtime".equals(listen.mode());
                    if (manualMode) {
                        manualCollecting = true;
                        manualBuffer.reset();
                    } else {
                        ensureVadPipeline();
                        if (spotter != null && realtimeMode) {
                            // 服务端唤醒:进入待唤醒,语音先过 KWS
                            awaitingWake = true;
                            lastDialogActivity = System.currentTimeMillis();
                            spotter.reset();
                        }
                    }
                }
                case "stop" -> {
                    if (manualCollecting) {
                        manualCollecting = false;
                        finishManualUtterance();
                    }
                }
                default -> log.debug("未知 listen state: {}", listen.state());
            }
        }

        void onAudioPacket(byte[] opusPacket) {
            final byte[] pcm;
            try {
                pcm = decoder.decodePacket(opusPacket);
            } catch (RuntimeException e) {
                log.warn("Opus 解码失败,丢弃帧: {}", e.getMessage());
                return;
            }
            if (manualCollecting) {
                manualBuffer.write(pcm, 0, pcm.length);
            } else if (!manualMode) {
                if (awaitingWake) {
                    // 待唤醒:语音只过 KWS,命中才进入对话(唤醒词音频本身不入识别)
                    String hit = spotter.accept(pcm);
                    if (hit != null) {
                        awaitingWake = false;
                        lastDialogActivity = System.currentTimeMillis();
                        log.info("xiaozhi 服务端唤醒: {} ({})", hit, session.getId());
                    }
                    return;
                }
                ensureVadPipeline();
                mic.submit(pcm);
            }
            // manual 模式收集窗外的杂散帧直接忽略
        }

        /** manual:listen stop 即语句边界,直接 ASR → 回答(不经过 VAD)。 */
        private void finishManualUtterance() {
            byte[] pcm = manualBuffer.toByteArray();
            manualBuffer.reset();
            if (pcm.length < MIN_UTTERANCE_BYTES) {
                return;
            }
            long durationMs = pcm.length / 2L * 1000 / DEVICE_RATE;
            String text = asr.transcribe(new SpeechSegment(pcm, DEVICE_RATE, 0, durationMs)).strip();
            if (text.isEmpty()) {
                return;
            }
            lastUserText = text;
            sendText(XiaozhiProtocol.stt(sessionId, text));
            beginResponse();
            manualSpeak = null;
            textPipeline.speak(text, chat).subscribe(new AudioForwarder(false));
        }

        /** auto/realtime:连续音频流经 VoicePipeline 双工(VAD 切句 + barge-in)。 */
        private synchronized void ensureVadPipeline() {
            if (vadStarted) {
                return;
            }
            vadStarted = true;
            VoicePipeline voice = new VoicePipeline(vad, asr, llm, tts, chat);
            vadDownstream = null;
            voice.listenAndRespond(mic, new VoicePipeline.Callbacks(
                    text -> {
                        lastUserText = text;
                        lastDialogActivity = System.currentTimeMillis();
                        sendText(XiaozhiProtocol.stt(sessionId, text));
                    },
                    () -> {
                        // realtime 全双工:播放期用户开口,VAD 原生打断
                        aborted = true;
                        sendTtsStop();
                    },
                    null, null,
                    () -> {
                        lastDialogActivity = System.currentTimeMillis();
                        beginResponse();
                    },
                    () -> {
                        lastDialogActivity = System.currentTimeMillis();
                        endResponse();
                    }))
                    .subscribe(new AudioForwarder(true));
        }

        void onAbort() {
            if (!responding) {
                return;
            }
            aborted = true;
            Flow.Subscription speak = manualSpeak;
            if (speak != null) {
                speak.cancel();
            }
            endResponse();
            sendTtsStop();
        }

        /** 回答开始:情感 + tts start + 打开本回答的 Opus 出站链。 */
        private synchronized void beginResponse() {
            closeOutChain();          // 打断遗留的旧链先收掉(其编码线程可能还在 pacing)
            responding = true;
            aborted = false;
            sendText(XiaozhiProtocol.llm(sessionId, XiaozhiProtocol.guessEmotion(lastUserText)));
            sendText(XiaozhiProtocol.tts(sessionId, "start"));
            SubmissionPublisher<byte[]> out = new SubmissionPublisher<>(senderExecutor, 64);
            pcmOut = out;
            // 每个回答用独立 OpusEncoder:libopus 句柄不可跨回答(并发/打断)复用
            OpusEncoder encoder = new OpusEncoder(DOWNLINK_RATE, 1, 24000, DOWNLINK_FRAME_MS);
            // Opus 60ms 帧 → 逐帧 pacing 下发;末帧发完(流关闭+补零)后回 tts stop
            encoder.encode(out).subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(byte[] packet) {
                    if (!aborted) {
                        send(session, packet);
                    }
                    try {
                        Thread.sleep(PACING_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    log.warn("Opus 编码失败", throwable);
                    encoder.close();
                }

                @Override
                public void onComplete() {
                    encoder.close();
                    if (!aborted) {
                        sendTtsStop();
                    }
                }
            });
        }

        /** 回答音频流结束:关闭 Opus 链(补零冲刷 → sender onComplete → tts stop)。 */
        private synchronized void endResponse() {
            responding = false;
            closeOutChain();
        }

        /** 关闭当前 Opus 出站链(幂等)。 */
        private void closeOutChain() {
            SubmissionPublisher<byte[]> out = pcmOut;
            pcmOut = null;
            if (out != null) {
                out.close();
            }
        }

        private void sendTtsStop() {
            sendText(XiaozhiProtocol.tts(sessionId, "stop"));
        }

        /** TTS 音频块(PCM16 原生采样率)→ 重采样 24k → 本回答的 Opus 链。 */
        private final class AudioForwarder implements Flow.Subscriber<byte[]> {

            private final boolean vadPath;

            AudioForwarder(boolean vadPath) {
                this.vadPath = vadPath;
            }

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                if (vadPath) {
                    vadDownstream = subscription;
                } else {
                    manualSpeak = subscription;
                }
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(byte[] chunk) {
                SubmissionPublisher<byte[]> out = pcmOut;
                if (out == null || aborted) {
                    return;   // 本回答已结束/被打断,迟到音频块丢弃
                }
                try {
                    out.submit(ttsSampleRate == DOWNLINK_RATE ? chunk
                            : PcmResampler.resample(chunk, ttsSampleRate, DOWNLINK_RATE));
                } catch (IllegalStateException closed) {
                    // 出站链刚被关闭(末帧正在冲刷),丢弃该块
                }
            }

            @Override
            public void onError(Throwable throwable) {
                log.warn("xiaozhi 回答失败", throwable);
                endResponse();
            }

            @Override
            public void onComplete() {
                endResponse();
            }
        }

        void close() {
            mic.close();
            if (vadDownstream != null) {
                vadDownstream.cancel();
            }
            if (manualSpeak != null) {
                manualSpeak.cancel();
            }
            endResponse();
            decoder.close();
            if (spotter != null) {
                spotter.close();
            }
            if (watchdog != null) {
                watchdog.shutdown();
            }
            micExecutor.shutdown();
            senderExecutor.shutdown();
        }
    }
}
