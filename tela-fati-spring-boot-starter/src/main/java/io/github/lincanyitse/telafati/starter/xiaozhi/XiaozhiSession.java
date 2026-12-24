package io.github.lincanyitse.telafati.starter.xiaozhi;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.codec.OpusDecoder;
import io.github.lincanyitse.telafati.codec.OpusEncoder;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.PcmTtsEngine;
import io.github.lincanyitse.telafati.local.SherpaKeywordSpotter;
import io.github.lincanyitse.telafati.starter.ChatSession;
import io.github.lincanyitse.telafati.starter.EmotionResolver;
import io.github.lincanyitse.telafati.starter.TelaFatiPipeline;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.starter.VoicePipeline;
import io.github.lincanyitse.telafati.starter.WakeWordGate;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 与传输解耦的 xiaozhi 语音会话核心：统一处理 hello/listen/abort/goodbye 与音频包， 供 {@code /xiaozhi/v1/}
 * WebSocket（v1/v2/v3） 与内嵌 MQTT+UDP 网关复用同一套 ASR/LLM/TTS 与打断状态机。会话并发配额（{@code
 * EngineSessionGuard}）由外层适配器负责申请与释放。
 */
final class XiaozhiSession {

    private static final Logger LOGGER = LoggerFactory.getLogger(XiaozhiSession.class);
    private static final byte[] EOF = new byte[0];

    /** 传输输出回调（由 WebSocket 或 MQTT+UDP 适配器实现，内部自行保证线程安全与连接存活判断）。 */
    interface Output {
        void sendText(String json);

        void sendAudio(byte[] opusPacket, int timestampMs, int binaryVersion);

        void onPeerGoodbye();
    }

    private enum Mode {
        MANUAL,
        AUTO,
        REALTIME
    }

    private final String label;
    private final Output output;
    private final BiFunction<String, Integer, String> serverHelloFactory;
    private final StreamingVadEngine vad;
    private final AsrEngine asr;
    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine ttsPcm;
    private final TelaFatiProperties properties;
    private final EmotionResolver emotionResolver;

    final String sessionId = "sess_" + UUID.randomUUID().toString().replace("-", "");
    private final ChatSession chat;
    private final TelaFatiPipeline textPipeline;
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
    private volatile int binaryVersion;

    XiaozhiSession(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            TelaFatiProperties properties,
            EmotionResolver emotionResolver,
            String connectionLabel,
            int initialBinaryVersion,
            BiFunction<String, Integer, String> serverHelloFactory,
            Output output) {
        this.label = connectionLabel;
        this.output = output;
        this.serverHelloFactory = serverHelloFactory;
        this.vad = vad;
        this.asr = asr;
        this.llm = llm;
        this.properties = properties;
        TelaFatiProperties.Codec cc = properties.getCodec();
        this.ttsPcm = PcmTtsEngine.ensurePcm(tts, cc.getDownlinkSampleRate());
        this.emotionResolver =
                emotionResolver == null ? EmotionResolver.keywordHeuristic() : emotionResolver;
        this.chat = new ChatSession(llm);
        this.textPipeline = new TelaFatiPipeline(llm, ttsPcm);
        this.binaryVersion = normalizeVersion(initialBinaryVersion);
        this.uplinkRate = cc.getUplinkSampleRate();
        this.decoder = new OpusDecoder(uplinkRate, 1);
        this.micExecutor =
                Executors.newSingleThreadExecutor(
                        Thread.ofPlatform()
                                .name("tela-xiaozhi-mic-" + connectionLabel)
                                .daemon(true)
                                .factory());
        this.mic = new SubmissionPublisher<>(micExecutor, 512);

        TelaFatiProperties.WakeWord ww = properties.getWakeWord();
        if (ww.getModelDir() != null && !ww.getModelDir().isEmpty()) {
            try {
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
                                hit -> LOGGER.info("xiaozhi 服务端唤醒: {} ({})", hit, label));
            } catch (Throwable t) {
                decoder.close();
                micExecutor.shutdownNow();
                throw t;
            }
        } else {
            this.wakeGate = WakeWordGate.disabled();
        }
    }

    /** 处理设备上行 JSON 文本（来自 WS 文本帧或 MQTT PUBLISH）。 */
    void onText(String json) {
        if (closed || json == null) return;
        onJson(Json.tryParseObject(json));
    }

    /** 处理已解析的设备上行 JSON 根对象（内部不重复解析 JSON）。 */
    void onJson(Map<String, Object> root) {
        if (closed || root == null) return;
        XiaozhiProtocol.DeviceEvent event = XiaozhiProtocol.parseDeviceEvent(root);
        if (event instanceof XiaozhiProtocol.DeviceEvent.Hello hello) {
            applyNegotiatedVersion(root, hello.version());
            onHello(hello);
        } else if (event instanceof XiaozhiProtocol.DeviceEvent.Listen listen) {
            onListen(listen);
        } else if (event instanceof XiaozhiProtocol.DeviceEvent.Abort abort) {
            LOGGER.info("xiaozhi abort: {} ({})", abort.reason(), label);
            onAbort();
        } else if (event instanceof XiaozhiProtocol.DeviceEvent.Goodbye goodbye) {
            LOGGER.info("xiaozhi goodbye: session_id={} ({})", goodbye.sessionId(), label);
            output.onPeerGoodbye();
        } else {
            LOGGER.debug("忽略 xiaozhi 消息: {}", ((XiaozhiProtocol.DeviceEvent.Unknown) event).type());
        }
    }

    /** 处理 WS 二进制帧：按当前协商的 v1/v2/v3 拆头；畸形帧宽容忽略，type=1 走 JSON 分发。 */
    void onBinary(byte[] bytes) {
        if (closed || bytes == null) return;
        XiaozhiBinaryCodec.Frame frame = XiaozhiBinaryCodec.decode(binaryVersion, bytes);
        if (frame == null) {
            LOGGER.debug("忽略畸形/空白的 xiaozhi v{} 二进制帧（{} 字节）", binaryVersion, bytes.length);
            return;
        }
        if (frame.type() == XiaozhiBinaryCodec.TYPE_JSON) {
            onText(new String(frame.payload(), StandardCharsets.UTF_8));
        } else {
            onAudioPacket(frame.payload());
        }
    }

    private void applyNegotiatedVersion(Map<String, Object> root, int helloVersion) {
        if (root.containsKey("version")) {
            if (helloVersion >= 1 && helloVersion <= 3) {
                binaryVersion = helloVersion;
            } else {
                LOGGER.debug("hello.version={} 非法，回退二进制版本 1", helloVersion);
                binaryVersion = 1;
            }
        }
        // 若 hello 未显式携带 version 键，保留握手头协商的 initialBinaryVersion
    }

    private void onHello(XiaozhiProtocol.DeviceEvent.Hello hello) {
        TelaFatiProperties.Codec cc = properties.getCodec();
        sendText(serverHelloFactory.apply(sessionId, binaryVersion));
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

    private void onListen(XiaozhiProtocol.DeviceEvent.Listen listen) {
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
                    synchronized (this) {
                        manualCollecting = true;
                        manualBuffer = new ByteArrayOutputStream();
                    }
                } else {
                    ensureVadPipeline();
                    if (mode == Mode.REALTIME) wakeGate.arm();
                }
            }
            case "stop" -> {
                boolean shouldFinish;
                synchronized (this) {
                    shouldFinish = manualCollecting;
                    manualCollecting = false;
                }
                if (shouldFinish) {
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
            synchronized (this) {
                if (manualCollecting) {
                    int maxBytes = Math.max(uplinkRate, 1) * 2 * 60;
                    if (manualBuffer.size() + pcm.length > maxBytes) {
                        LOGGER.warn("xiaozhi 手动模式音频缓冲超过 60 秒，丢弃后续帧");
                    } else {
                        manualBuffer.write(pcm, 0, pcm.length);
                    }
                }
            }
        } else if (mode != Mode.MANUAL) {
            if (mode == Mode.REALTIME && !wakeGate.accept(pcm)) return;
            ensureVadPipeline();
            try {
                mic.submit(pcm);
            } catch (IllegalStateException ignored) {
                // 管线关闭期间迟到音频忽略
            }
        }
    }

    private void finishManualUtterance() {
        byte[] pcm;
        int rate;
        synchronized (this) {
            pcm = manualBuffer.toByteArray();
            manualBuffer = new ByteArrayOutputStream();
            rate = uplinkRate;
        }
        int minBytes = rate * 2 / 10; // <100ms 忽略
        if (pcm.length < minBytes || closed) return;
        try {
            long durationMs = pcm.length / 2L * 1000 / rate;
            String text = asr.transcribe(new SpeechSegment(pcm, rate, 0, durationMs)).strip();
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
                                this::onBargeInInternal,
                                null,
                                null,
                                () -> {
                                    wakeGate.setConversing(true);
                                    beginResponse();
                                },
                                this::onTurnEnd,
                                err -> {
                                    LOGGER.warn("xiaozhi 回合失败: {}", err.toString());
                                    onTurnEnd();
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

    private void onTurnEnd() {
        wakeGate.setConversing(false);
        endResponse();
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

    private void sendText(String json) {
        if (closed || json == null) return;
        output.sendText(json);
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
                synchronized (XiaozhiSession.this) {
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

    private final class DownlinkSession {
        private final LinkedBlockingQueue<byte[]> pcmQueue = new LinkedBlockingQueue<>();
        private final AtomicBoolean stopSent = new AtomicBoolean(false);
        private final AtomicBoolean aborted = new AtomicBoolean(false);
        private volatile Thread thread;
        private int mediaTimestampMs;

        void start() {
            Thread t =
                    Thread.ofPlatform()
                            .name("tela-xiaozhi-dl-" + label)
                            .daemon(true)
                            .unstarted(this::loop);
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

            try (OpusEncoder encoder = new OpusEncoder(rate, 1, cc.getDownlinkBitrate(), frameMs)) {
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
                        pending = pending.length == 0 ? chunk : PcmFrames.concat(pending, chunk);
                    }
                    if (aborted.get() || closed) break;

                    int offset = 0;
                    while (pending.length - offset >= frameBytes && !aborted.get() && !closed) {
                        byte[] frame = Arrays.copyOfRange(pending, offset, offset + frameBytes);
                        sendOpusFrame(encoder, frame, frameMs);
                        offset += frameBytes;
                        if (paceNanos > 0) LockSupport.parkNanos(paceNanos);
                        if (Thread.interrupted() && (aborted.get() || closed)) break;
                    }
                    pending =
                            offset == 0
                                    ? pending
                                    : offset < pending.length
                                            ? Arrays.copyOfRange(pending, offset, pending.length)
                                            : new byte[0];
                }

                if (sawEof && !aborted.get() && !closed) {
                    if (pending.length >= 2) {
                        byte[] frame = Arrays.copyOf(pending, frameBytes);
                        sendOpusFrame(encoder, frame, frameMs);
                    }
                    sendTtsStopOnce();
                }
            } catch (Throwable t) {
                if (!aborted.get() && !closed) {
                    LOGGER.warn("xiaozhi 下行编码线程异常: {}", t.getMessage());
                    sendTtsStopOnce();
                }
            } finally {
                synchronized (XiaozhiSession.this) {
                    if (downlink == this) downlink = null;
                }
            }
        }

        private void sendOpusFrame(OpusEncoder encoder, byte[] pcmFrame, int frameMs) {
            if (aborted.get() || closed) return;
            byte[] packet = encoder.encodeFrame(pcmFrame);
            output.sendAudio(packet, mediaTimestampMs, binaryVersion);
            mediaTimestampMs += frameMs;
        }
    }

    void close() {
        Flow.Subscription ans;
        Flow.Subscription vadSub;
        DownlinkSession dl;
        synchronized (this) {
            if (closed) return;
            closed = true;
            try {
                mic.close();
            } catch (Throwable ignored) {
                // 关闭阶段忽略 publisher 异常
            }
            ans = answerSubscription;
            vadSub = vadPipelineSubscription;
            dl = downlink;
        }
        // 锁外取消订阅：VAD cancel 可能回调进本会话，避免与会话锁互锁
        if (ans != null) ans.cancel();
        if (vadSub != null) vadSub.cancel();
        if (dl != null) dl.abortAndSendTtsStopOnce();
        decoder.close();
        wakeGate.close();
        micExecutor.shutdownNow();
    }

    private static int normalizeVersion(int v) {
        return v >= 1 && v <= 3 ? v : 1;
    }
}
