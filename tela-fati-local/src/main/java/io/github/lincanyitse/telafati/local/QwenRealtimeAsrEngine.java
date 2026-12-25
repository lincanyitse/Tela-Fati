package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.asr.StreamingAsrEngine;
import io.github.lincanyitse.telafati.asr.StreamingAsrSession;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.codec.AudioResampler;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 千问 Qwen3-ASR 实时语音识别 WebSocket 客户端（默认模型 {@code qwen3-asr-flash-realtime}，端点 {@code
 * /api-ws/v1/realtime?model=...}）。纯 JDK 内置 {@link WebSocket} + 自研 {@link Json} 实现，零第三方 WS/JSON/SDK
 * 依赖。
 *
 * <p>交互流程：连接后发送 {@code session.update} 并等待 {@code session.updated}；音频经 PCM16 重采样到目标采样率（默认 16kHz）后
 * 按约 100ms 分片以 {@code input_audio_buffer.append}（Base64）上行：
 *
 * <ul>
 *   <li>{@code mode=manual}（默认，适合外部 VAD 已切句的场景）：每段音频发完发 {@code input_audio_buffer.commit}，上游结束时发
 *       {@code session.finish}。
 *   <li>{@code mode=server_vad}（服务端 VAD）：配置 {@code turn_detection.type=server_vad}（threshold /
 *       silence_duration_ms）， 由服务端自动切句，上游结束时直接发 {@code session.finish}（VAD 模式禁止发 commit）。
 * </ul>
 *
 * <p>服务端事件映射：{@code conversation.item.input_audio_transcription.text} 的 {@code text + stash} 作为
 * {@link TranscriptEvent#partialTranscript}，{@code .completed} 的 {@code transcript} 作为 {@link
 * TranscriptEvent#finalTranscript}，收到 {@code session.finished} 后完成并关闭连接。 既支持 {@link
 * #transcribe(Flow.Publisher)} 复用一条连接连续识别多段语音（带中间结果事件），也支持 {@link #transcribe(SpeechSegment)}
 * 逐段识别（供 {@code VoicePipeline} 直接调用）。
 */
public final class QwenRealtimeAsrEngine implements StreamingAsrEngine {

    /** 默认百炼 WebSocket 根地址。 */
    public static final String DEFAULT_WS_BASE = "wss://dashscope.aliyuncs.com";

    /** 默认模型 ID。 */
    public static final String DEFAULT_MODEL = "qwen3-asr-flash-realtime";

    private static final String DEFAULT_WS_PATH = "/api-ws/v1/realtime";
    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final int sampleRate;
    private final String language;
    private final String corpus;
    private final boolean serverVad;
    private final double vadThreshold;
    private final int silenceDurationMs;
    private final String workspaceId;
    private final Map<String, Object> extraSession;
    private final Duration connectTimeout;
    private final long sessionTimeoutSeconds;
    private final Set<PushSubscription<TelaFatiEvent>> activeSessions =
            ConcurrentHashMap.newKeySet();
    private final Set<StreamingAsrSession> openStreamingSessions = ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建 Qwen 实时 ASR WebSocket 引擎（manual 切句模式、16kHz 采样率）。
     *
     * @param baseUrl WS 根地址或完整地址（支持 {@code wss://}、{@code ws://}、{@code https://} 自动转 {@code
     *     wss://}）
     * @param apiKey 百炼 API Key（必填）
     * @param model 模型 ID（null 用 {@link #DEFAULT_MODEL}）
     */
    public QwenRealtimeAsrEngine(String baseUrl, String apiKey, String model) {
        this(
                baseUrl,
                apiKey,
                model,
                16000,
                null,
                null,
                "manual",
                0.2,
                800,
                null,
                Map.of(),
                StreamingHttpSupport.newHttpClient(null),
                10,
                120);
    }

    /**
     * 创建 Qwen 实时 ASR WebSocket 引擎（完整参数）。
     *
     * @param baseUrl WS 根地址（可带域名前缀或完整 {@code /api-ws/v1/realtime} 路径）
     * @param apiKey 百炼 API Key（必填）
     * @param model 模型 ID
     * @param sampleRate 上行 PCM16 采样率（官方支持 {@code 16000}、{@code 8000}，默认 16000）
     * @param language 语种提示（如 {@code "zh"}、{@code "en"}，null 自动识别）
     * @param corpus 上下文热词/语料文本（映射 {@code input_audio_transcription.corpus.text}，可空）
     * @param mode {@code "manual"}（默认）或 {@code "server_vad"}/{@code "vad"}
     * @param vadThreshold VAD 阈值（仅 server_vad 模式，默认 0.2）
     * @param silenceDurationMs 端点静音判停毫秒数（仅 server_vad 模式，默认 800）
     * @param workspaceId 百炼业务空间 ID（非空时通过 {@code X-DashScope-WorkSpace} 头发送）
     * @param extraSession 合并进 {@code session.update.session} 的额外参数
     * @param httpClient HTTP 客户端
     * @param connectTimeoutSeconds 连接与握手超时秒数
     * @param sessionTimeoutSeconds 单次会话最大等待秒数
     */
    public QwenRealtimeAsrEngine(
            String baseUrl,
            String apiKey,
            String model,
            int sampleRate,
            String language,
            String corpus,
            String mode,
            double vadThreshold,
            int silenceDurationMs,
            String workspaceId,
            Map<String, Object> extraSession,
            HttpClient httpClient,
            long connectTimeoutSeconds,
            long sessionTimeoutSeconds) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException(
                    "Qwen 实时 ASR WebSocket 需要 api-key（百炼 API Key），请设置 tela.fati.providers.<name>.api-key");
        }
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = apiKey.strip();
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
        this.sampleRate = sampleRate > 0 ? sampleRate : 16000;
        this.language = language == null || language.isBlank() ? null : language.strip();
        this.corpus = corpus == null || corpus.isBlank() ? null : corpus;
        String m = mode == null ? "manual" : mode.strip().toLowerCase(Locale.ROOT);
        this.serverVad = m.equals("server_vad") || m.equals("vad");
        this.vadThreshold = vadThreshold;
        this.silenceDurationMs = silenceDurationMs > 0 ? silenceDurationMs : 800;
        this.workspaceId = workspaceId;
        this.extraSession = extraSession == null ? Map.of() : new LinkedHashMap<>(extraSession);
        long ct = connectTimeoutSeconds > 0 ? connectTimeoutSeconds : 10;
        this.connectTimeout = Duration.ofSeconds(ct);
        this.sessionTimeoutSeconds = sessionTimeoutSeconds > 0 ? sessionTimeoutSeconds : 120;
        this.endpoint =
                StreamingHttpSupport.resolveWebSocketEndpoint(
                        baseUrl, DEFAULT_WS_BASE, DEFAULT_WS_PATH, this.model);
    }

    @Override
    public Flow.Publisher<TelaFatiEvent> transcribe(Flow.Publisher<SpeechSegment> segments) {
        Objects.requireNonNull(segments, "segments");
        return subscriber -> {
            PushSubscription<TelaFatiEvent> sub =
                    new PushSubscription<>(subscriber, activeSessions);
            AsrSession session = new AsrSession(sub);
            subscriber.onSubscribe(sub);
            if (sub.isTerminated()) return;
            if (!running) {
                sub.fail(new IllegalStateException(name() + " 已关闭"));
                return;
            }
            try {
                segments.subscribe(session.inbox.subscriber());
            } catch (RuntimeException e) {
                sub.fail(e);
                return;
            }
            sub.start("tela-qwen-realtime-asr", session::run);
        };
    }

    private final class AsrSession {
        private final PushSubscription<TelaFatiEvent> sub;
        private final SegmentInbox inbox;
        private final CountDownLatch sessionUpdatedLatch = new CountDownLatch(1);
        private final CountDownLatch finishedLatch = new CountDownLatch(1);
        private final AtomicReference<WebSocket> wsRef = new AtomicReference<>();
        private final AtomicReference<Throwable> errorRef = new AtomicReference<>();
        private volatile boolean finishedReceived;

        AsrSession(PushSubscription<TelaFatiEvent> sub) {
            this.sub = sub;
            this.inbox = new SegmentInbox(sub);
            sub.bindCloser(this::abortSocket);
        }

        void abortSocket() {
            WebSocket ws = wsRef.getAndSet(null);
            if (ws != null) ws.abort();
        }

        void run() throws Exception {
            Map<String, String> headers = WsClientSupport.buildHeaders(apiKey, workspaceId, true);
            WsClientSupport.FrameListener listener = new AsrFrameListener();
            WebSocket ws =
                    WsClientSupport.connect(
                            httpClient, endpoint, headers, listener, connectTimeout);
            wsRef.set(ws);
            if (sub.isTerminated()) {
                ws.abort();
                return;
            }

            boolean updated =
                    sessionUpdatedLatch.await(
                            Math.min(sessionTimeoutSeconds, connectTimeout.getSeconds() + 20),
                            TimeUnit.SECONDS);
            if (sub.isTerminated()) return;
            if (!updated || errorRef.get() != null) {
                failWith(errorRef.get(), "等待 Qwen 实时 ASR session.updated 超时");
                return;
            }

            int chunkBytes = Math.max(640, sampleRate * 2 / 10);
            while (!sub.isTerminated()) {
                Throwable err = errorRef.get();
                if (err != null) {
                    sub.fail(err);
                    return;
                }
                Object item = inbox.poll();
                if (item == null) continue;
                if (item == SegmentInbox.END) break;
                if (item instanceof SegmentInbox.ErrorSignal es) {
                    sub.fail(es.error());
                    return;
                }
                if (item instanceof SpeechSegment seg) {
                    sendSegmentAudio(ws, seg, chunkBytes);
                    inbox.requestNext();
                    if (sub.isTerminated()) return;
                }
            }
            if (sub.isTerminated()) return;
            if (errorRef.get() != null) {
                sub.fail(errorRef.get());
                return;
            }

            ws.sendText(WsClientSupport.realtimeEventJson("session.finish", null), true)
                    .get(connectTimeout.getSeconds(), TimeUnit.SECONDS);
            boolean finished = finishedLatch.await(sessionTimeoutSeconds, TimeUnit.SECONDS);
            if (sub.isTerminated()) return;
            if (errorRef.get() != null) {
                sub.fail(errorRef.get());
                return;
            }
            if (!finished) {
                failWith(null, "等待 Qwen 实时 ASR session.finished 超时");
                return;
            }
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "finished");
            sub.complete();
        }

        private void failWith(Throwable cause, String fallback) {
            if (sub.isTerminated()) return;
            sub.fail(cause != null ? cause : new IllegalStateException(fallback));
            abortSocket();
        }

        private void sendSegmentAudio(WebSocket ws, SpeechSegment seg, int chunkBytes)
                throws Exception {
            sendAppendAudio(ws, seg, chunkBytes, sub::isTerminated);
            if (!serverVad && !sub.isTerminated()) {
                ws.sendText(
                                WsClientSupport.realtimeEventJson(
                                        "input_audio_buffer.commit", Map.of()),
                                true)
                        .get(connectTimeout.getSeconds(), TimeUnit.SECONDS);
            }
        }

        private final class AsrFrameListener extends WsClientSupport.FrameListener {
            @Override
            void onOpenFrame(WebSocket ws) {
                ws.sendText(sessionUpdateJson(), true);
            }

            @Override
            void onTextFrame(WebSocket ws, String text) {
                Map<String, Object> json = Json.tryParseObject(text);
                if (json == null || sub.isTerminated()) return;
                String type = Json.str(json.get("type"), "");
                switch (type) {
                    case "session.updated" -> sessionUpdatedLatch.countDown();
                    case "conversation.item.input_audio_transcription.text" -> {
                        String partial =
                                Json.str(json.get("text"), "") + Json.str(json.get("stash"), "");
                        if (!partial.isBlank()) {
                            sub.emit(TranscriptEvent.partialTranscript(partial));
                        }
                    }
                    case "conversation.item.input_audio_transcription.completed" -> {
                        String transcript = Json.str(json.get("transcript"), "");
                        sub.emit(TranscriptEvent.finalTranscript(transcript.strip()));
                    }
                    case "session.finished" -> {
                        finishedReceived = true;
                        finishedLatch.countDown();
                    }
                    case "error" -> {
                        errorRef.compareAndSet(
                                null,
                                new IllegalStateException(
                                        StreamingHttpSupport.describeStreamError(
                                                "Qwen 实时 ASR", json, "服务端返回 error 事件")));
                        WsClientSupport.countDownAll(sessionUpdatedLatch, finishedLatch);
                    }
                    default -> {
                        // session.created、speech_started/stopped、committed 等状态事件无需转为转写结果
                    }
                }
            }

            @Override
            void onClosed(int statusCode, String reason) {
                WsClientSupport.recordClose(
                        errorRef,
                        finishedReceived,
                        true,
                        "Qwen 实时 ASR WebSocket 异常关闭",
                        statusCode,
                        reason,
                        sessionUpdatedLatch,
                        finishedLatch);
            }

            @Override
            void onTransportError(Throwable error) {
                WsClientSupport.recordTransportError(
                        errorRef,
                        sub,
                        "Qwen 实时 ASR WebSocket",
                        error,
                        sessionUpdatedLatch,
                        finishedLatch);
            }
        }
    }

    private Map<String, Object> buildSessionConfig() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("modalities", List.of("text"));
        s.put("input_audio_format", "pcm");
        s.put("sample_rate", sampleRate);
        Map<String, Object> trans = new LinkedHashMap<>();
        if (language != null) trans.put("language", language);
        if (corpus != null) trans.put("corpus", Map.of("text", corpus));
        s.put("input_audio_transcription", trans);
        if (serverVad) {
            Map<String, Object> vad = new LinkedHashMap<>();
            vad.put("type", "server_vad");
            vad.put("threshold", vadThreshold);
            vad.put("silence_duration_ms", silenceDurationMs);
            s.put("turn_detection", vad);
        } else {
            s.put("turn_detection", null);
        }
        StreamingHttpSupport.mergeProtected(s, extraSession, "sample_rate", "input_audio_format");
        return s;
    }

    private String sessionUpdateJson() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("session", buildSessionConfig());
        return WsClientSupport.realtimeEventJson("session.update", fields);
    }

    private void sendAppendAudio(
            WebSocket ws, SpeechSegment seg, int chunkBytes, BooleanSupplier stopped)
            throws Exception {
        byte[] pcm = seg.pcm();
        if (pcm.length == 0) return;
        byte[] pcm16k =
                seg.sampleRate() == sampleRate
                        ? pcm
                        : AudioResampler.resample(pcm, seg.sampleRate(), sampleRate, 1);
        long sendTimeoutSec = connectTimeout.getSeconds();
        for (int offset = 0;
                offset < pcm16k.length && !stopped.getAsBoolean();
                offset += chunkBytes) {
            int end = Math.min(offset + chunkBytes, pcm16k.length);
            String b64 =
                    Base64.getEncoder().encodeToString(Arrays.copyOfRange(pcm16k, offset, end));
            // 高频分片直接拼固定字段 JSON：event_id 为 hex、audio 为 Base64，均不含需转义字符
            String json =
                    "{\"event_id\":\""
                            + WsClientSupport.newEventId()
                            + "\",\"type\":\"input_audio_buffer.append\",\"audio\":\""
                            + b64
                            + "\"}";
            ws.sendText(json, true).get(sendTimeoutSec, TimeUnit.SECONDS);
        }
    }

    @Override
    public boolean supportsStreamingSession() {
        return true;
    }

    /**
     * 打开复用一条 WebSocket / 一个 session 的长连接流式识别会话：连接后只做一次 {@code session.update} 握手；{@code
     * manual}（默认）模式每句 {@code endSegment} 发送 {@code input_audio_buffer.commit} 定稿并等待该句 {@code
     * .completed}，直到 {@link StreamingAsrSession#close()} 才释放连接。
     *
     * <p>外层 VAD 已切好完整 {@link SpeechSegment} 时推荐 {@code mode: manual}（{@code
     * turn_detection=null}），此时 {@code vad-threshold}/{@code silence-duration-ms} 不生效，无需关闭内层 VAD
     * 以外的额外配置。{@code server_vad} 模式协议禁止 {@code commit}，{@code endSegment} 只等待服务端下一次 VAD
     * final（外层已切句场景请勿叠加）。
     */
    @Override
    public StreamingAsrSession openStreamingSession(
            Consumer<TranscriptEvent> listener, Consumer<Throwable> onError) {
        Objects.requireNonNull(listener, "listener");
        if (!running) throw new IllegalStateException(name() + " 已关闭");
        QwenSessionFrameListener frameListener = new QwenSessionFrameListener(sessionUpdateJson());
        final WebSocket ws;
        try {
            ws =
                    WsClientSupport.connect(
                            httpClient,
                            endpoint,
                            WsClientSupport.buildHeaders(apiKey, workspaceId, true),
                            frameListener,
                            connectTimeout);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Qwen 实时 ASR 连接失败: " + WsClientSupport.errorSummary(e),
                    WsClientSupport.unwrap(e));
        }

        boolean updated;
        try {
            updated =
                    frameListener.sessionUpdatedLatch.await(
                            Math.min(sessionTimeoutSeconds, connectTimeout.getSeconds() + 20),
                            TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            ws.abort();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 Qwen 实时 ASR session.updated 被中断", e);
        }
        Throwable openError = frameListener.openErrorRef.get();
        if (!updated || openError != null || !running) {
            ws.abort();
            if (openError != null) {
                throw new IllegalStateException(openError.getMessage(), openError);
            }
            throw new IllegalStateException(
                    running ? "等待 Qwen 实时 ASR session.updated 超时" : name() + " 已关闭");
        }

        QwenSession session = new QwenSession(ws, listener, onError);
        frameListener.attach(session);
        openStreamingSessions.add(session);
        session.start();
        return session;
    }

    private final class QwenSession extends WsAsrSessionSupport {
        private final BlockingQueue<String> completedResults = new LinkedBlockingQueue<>();
        private boolean audioInTurn;

        QwenSession(WebSocket ws, Consumer<TranscriptEvent> listener, Consumer<Throwable> onError) {
            super(ws, listener, onError, openStreamingSessions);
        }

        void start() {
            startWorker("tela-qwen-realtime-session");
        }

        void offerCompleted(String transcript) {
            completedResults.offer(transcript);
        }

        @Override
        protected void runLoop() throws Exception {
            int chunkBytes = Math.max(640, sampleRate * 2 / 10);
            while (isOpen()) {
                Object cmd = pollCommand();
                if (cmd == null) continue;
                if (cmd instanceof PushCommand pc) {
                    // 上一句 EndCommand 已阻塞等到 .completed 后才会走到这里，保证下一轮 append 不串入上一句
                    sendAppendAudio(ws, pc.segment(), chunkBytes, () -> !isOpen());
                    audioInTurn = true;
                } else if (cmd instanceof EndCommand ec) {
                    if (!audioInTurn) {
                        completeFuture(ec.future(), "");
                        continue;
                    }
                    audioInTurn = false;
                    if (!serverVad) {
                        ws.sendText(
                                        WsClientSupport.realtimeEventJson(
                                                "input_audio_buffer.commit", Map.of()),
                                        true)
                                .get(connectTimeout.getSeconds(), TimeUnit.SECONDS);
                    }
                    String text = completedResults.poll(sessionTimeoutSeconds, TimeUnit.SECONDS);
                    if (!isOpen()) return;
                    if (text == null) {
                        throw new IllegalStateException("等待 Qwen 实时 ASR 识别定稿（.completed）超时");
                    }
                    completeFuture(ec.future(), text);
                }
            }
        }
    }

    private final class QwenSessionFrameListener extends WsClientSupport.FrameListener {
        private final String sessionUpdateJson;
        final CountDownLatch sessionUpdatedLatch = new CountDownLatch(1);
        final AtomicReference<Throwable> openErrorRef = new AtomicReference<>();
        private volatile QwenSession session;

        QwenSessionFrameListener(String sessionUpdateJson) {
            this.sessionUpdateJson = sessionUpdateJson;
        }

        void attach(QwenSession s) {
            this.session = s;
        }

        @Override
        void onOpenFrame(WebSocket ws) {
            ws.sendText(sessionUpdateJson, true);
        }

        @Override
        void onTextFrame(WebSocket ws, String text) {
            Map<String, Object> json = Json.tryParseObject(text);
            if (json == null) return;
            String type = Json.str(json.get("type"), "");
            QwenSession s = session;
            switch (type) {
                case "session.updated" -> sessionUpdatedLatch.countDown();
                case "conversation.item.input_audio_transcription.text" -> {
                    if (s == null || !s.isOpen()) return;
                    String partial =
                            Json.str(json.get("text"), "") + Json.str(json.get("stash"), "");
                    if (!partial.isBlank()) {
                        s.emitTranscript(TranscriptEvent.partialTranscript(partial));
                    }
                }
                case "conversation.item.input_audio_transcription.completed" -> {
                    if (s == null || !s.isOpen()) return;
                    String transcript = Json.str(json.get("transcript"), "").strip();
                    // 先同步发 final 回调再投递结果唤醒 worker，保证回调严格先于 endSegment future 完成
                    s.emitTranscript(TranscriptEvent.finalTranscript(transcript));
                    s.offerCompleted(transcript);
                }
                case "session.finished" -> {
                    if (s != null && s.isOpen()) {
                        s.failSession(
                                new IllegalStateException("Qwen 实时 ASR 服务端结束会话（session.finished）"));
                    }
                }
                case "error" -> {
                    IllegalStateException err =
                            new IllegalStateException(
                                    StreamingHttpSupport.describeStreamError(
                                            "Qwen 实时 ASR", json, "服务端返回 error 事件"));
                    failOrStore(s, err);
                }
                default -> {
                    // session.created、speech_started/stopped、committed 等状态事件无需转为转写结果
                }
            }
        }

        /** 会话已 attach 则让活动会话失败；仍在初始化（尚未 attach）则记录 openError 并唤醒等待。 */
        private void failOrStore(QwenSession s, RuntimeException err) {
            if (s != null) {
                if (s.isOpen()) s.failSession(err);
            } else {
                openErrorRef.compareAndSet(null, err);
                sessionUpdatedLatch.countDown();
            }
        }

        @Override
        void onClosed(int statusCode, String reason) {
            QwenSession s = session;
            if (s == null) {
                failOrStore(
                        null,
                        new IllegalStateException(
                                "Qwen 实时 ASR WebSocket 初始化期间关闭: code=" + statusCode));
                return;
            }
            if (!s.isOpen()) return;
            if (statusCode == WebSocket.NORMAL_CLOSURE) {
                s.close();
            } else {
                s.failSession(
                        new IllegalStateException(
                                "Qwen 实时 ASR WebSocket 异常关闭: code="
                                        + statusCode
                                        + ", reason="
                                        + reason));
            }
        }

        @Override
        void onTransportError(Throwable error) {
            IllegalStateException err =
                    new IllegalStateException(
                            "Qwen 实时 ASR WebSocket 异常: " + WsClientSupport.errorSummary(error),
                            WsClientSupport.unwrap(error));
            failOrStore(session, err);
        }
    }

    @Override
    public String name() {
        return "dashscope-realtime-asr";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        running = false;
        StreamingHttpSupport.cancelAll(activeSessions);
        for (StreamingAsrSession session : List.copyOf(openStreamingSessions)) {
            session.close();
        }
        openStreamingSessions.clear();
    }
}
