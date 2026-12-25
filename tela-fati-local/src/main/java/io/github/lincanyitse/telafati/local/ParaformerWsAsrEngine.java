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
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 阿里云百炼 Paraformer / Fun-ASR / Qwen-Audio-ASR 实时语音识别 WebSocket 客户端（DashScope 双工协议 {@code
 * /api-ws/v1/inference}， {@code task="asr", function="recognition"}，默认模型 {@code
 * paraformer-realtime-v2}）。 纯 JDK 内置 {@link WebSocket} + 自研 {@link Json} 实现，零第三方依赖。
 *
 * <p>与 {@link QwenRealtimeAsrEngine} 的区别：本引擎走 DashScope 双工任务帧协议，音频通过 <b>WebSocket
 * 二进制帧</b>上行（真正的流式音频上行， 不是 Base64 JSON），适合 {@code paraformer-realtime-v2}、{@code
 * fun-asr-realtime}、{@code qwen-audio-3.1-asr-flash-streaming} 等模型。 若要用 Qwen3-ASR 的 Realtime 协议请选
 * {@code dashscope-realtime-asr}。
 *
 * <p>流程：{@code run-task}（注意必须携带非 null 的 {@code payload.input={}}，否则官方网关报 Missing required
 * parameter） -&gt; 等待 {@code task-started} -&gt; 持续发送二进制 PCM16 帧（自动重采样至 {@code sample-rate}）-&gt;
 * 上游结束时发 {@code finish-task} -&gt; 收齐 {@code result-generated} 与 {@code task-finished} 后完成。{@code
 * sentence.sentence_end=true} 映射 {@code FINAL_TRANSCRIPT}， 否则映射 {@code PARTIAL_TRANSCRIPT}。
 */
public final class ParaformerWsAsrEngine implements StreamingAsrEngine {

    /** 默认 DashScope WebSocket 根地址。 */
    public static final String DEFAULT_WS_BASE = "wss://dashscope.aliyuncs.com";

    /** 默认模型 ID。 */
    public static final String DEFAULT_MODEL = "paraformer-realtime-v2";

    private static final String DEFAULT_WS_PATH = "/api-ws/v1/inference";
    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final String format;
    private final int sampleRate;
    private final String language;
    private final boolean realtimePacing;
    private final Map<String, Object> extraParameters;
    private final String workspaceId;
    private final Duration connectTimeout;
    private final long timeoutSeconds;
    private final Set<PushSubscription<TelaFatiEvent>> activeSessions =
            ConcurrentHashMap.newKeySet();
    private final Set<StreamingAsrSession> openStreamingSessions = ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建 Paraformer 实时 ASR WebSocket 引擎（16kHz PCM 二进制上行）。
     *
     * @param baseUrl WS 根地址或完整地址（支持 {@code wss://}、{@code https://} 自动转换）
     * @param apiKey 百炼 API Key（必填）
     * @param model 模型 ID（默认 {@code paraformer-realtime-v2}）
     */
    public ParaformerWsAsrEngine(String baseUrl, String apiKey, String model) {
        this(
                baseUrl,
                apiKey,
                model,
                16000,
                null,
                false,
                Map.of(),
                null,
                StreamingHttpSupport.newHttpClient(null),
                15,
                120);
    }

    /**
     * 创建 Paraformer 实时 ASR WebSocket 引擎（完整参数）。
     *
     * @param baseUrl WS 根地址
     * @param apiKey 百炼 API Key
     * @param model 模型 ID
     * @param sampleRate 上行采样率（默认 16000）
     * @param language 语种提示（非空写入 {@code language_hints}，如 {@code "zh"}）
     * @param realtimePacing 发送音频块时是否按真实时长休眠节流（true 模拟麦克风实时节奏，默认 false 尽快发送）
     * @param extraParameters 额外合并进 {@code payload.parameters} 的参数（如 {@code
     *     semantic_punctuation_enabled}、{@code max_sentence_silence}、{@code
     *     disfluency_removal_enabled} 等）
     * @param workspaceId 百炼业务空间 ID（可空）
     * @param httpClient HTTP 客户端
     * @param connectTimeoutSeconds 连接与任务启动超时秒数
     * @param timeoutSeconds 识别会话总超时秒数
     */
    public ParaformerWsAsrEngine(
            String baseUrl,
            String apiKey,
            String model,
            int sampleRate,
            String language,
            boolean realtimePacing,
            Map<String, Object> extraParameters,
            String workspaceId,
            HttpClient httpClient,
            long connectTimeoutSeconds,
            long timeoutSeconds) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException(
                    "Paraformer WebSocket ASR 需要 api-key（百炼 API Key），请设置 tela.fati.providers.<name>.api-key");
        }
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = apiKey.strip();
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
        this.sampleRate = sampleRate > 0 ? sampleRate : 16000;
        this.format = "pcm";
        this.language = language == null || language.isBlank() ? null : language.strip();
        this.realtimePacing = realtimePacing;
        this.extraParameters =
                extraParameters == null ? Map.of() : new LinkedHashMap<>(extraParameters);
        this.workspaceId = workspaceId;
        this.connectTimeout =
                Duration.ofSeconds(connectTimeoutSeconds > 0 ? connectTimeoutSeconds : 15);
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : 120;
        this.endpoint =
                StreamingHttpSupport.resolveWebSocketEndpoint(
                        baseUrl, DEFAULT_WS_BASE, DEFAULT_WS_PATH, null);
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
            sub.start("tela-paraformer-ws-asr", session::run);
        };
    }

    private final class AsrSession {
        private final PushSubscription<TelaFatiEvent> sub;
        private final SegmentInbox inbox;
        private final String taskId = WsClientSupport.newTaskId();
        private final CountDownLatch taskStartedLatch = new CountDownLatch(1);
        private final CountDownLatch doneLatch = new CountDownLatch(1);
        private final AtomicReference<WebSocket> wsRef = new AtomicReference<>();
        private final AtomicReference<Throwable> errorRef = new AtomicReference<>();
        private volatile boolean taskFinished;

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
            Map<String, String> headers = WsClientSupport.buildHeaders(apiKey, workspaceId, false);
            WsClientSupport.FrameListener listener = new AsrFrameListener();
            WebSocket ws =
                    WsClientSupport.connect(
                            httpClient, endpoint, headers, listener, connectTimeout);
            wsRef.set(ws);
            if (sub.isTerminated()) {
                ws.abort();
                return;
            }

            boolean started = taskStartedLatch.await(connectTimeout.toSeconds(), TimeUnit.SECONDS);
            if (sub.isTerminated()) return;
            if (errorRef.get() != null) {
                sub.fail(errorRef.get());
                return;
            }
            if (!started) {
                sub.fail(new IllegalStateException("Paraformer WS 等待 task-started 超时"));
                return;
            }

            int chunkBytes = Math.max(640, sampleRate * 2 / 10);
            while (!sub.isTerminated()) {
                if (errorRef.get() != null) {
                    sub.fail(errorRef.get());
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

            Map<String, Object> finPayload = Map.of("input", Map.of());
            ws.sendText(WsClientSupport.duplexActionJson("finish-task", taskId, finPayload), true)
                    .get(connectTimeout.toSeconds(), TimeUnit.SECONDS);
            boolean finished = doneLatch.await(timeoutSeconds, TimeUnit.SECONDS);
            if (sub.isTerminated()) return;
            if (errorRef.get() != null) {
                sub.fail(errorRef.get());
                return;
            }
            if (!finished || !taskFinished) {
                sub.fail(new IllegalStateException("Paraformer WS 等待 task-finished 超时或连接关闭"));
                return;
            }
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            sub.complete();
        }

        private void sendSegmentAudio(WebSocket ws, SpeechSegment seg, int chunkBytes)
                throws Exception {
            sendPcmBinary(ws, seg, chunkBytes, sub::isTerminated);
        }

        private final class AsrFrameListener extends WsClientSupport.FrameListener {
            @Override
            void onOpenFrame(WebSocket ws) {
                ws.sendText(runTaskJson(taskId), true);
            }

            @Override
            void onTextFrame(WebSocket ws, String text) {
                Map<String, Object> json = Json.tryParseObject(text);
                if (json == null || sub.isTerminated()) return;
                String event = Json.strAt(json, "", "header", "event");
                switch (event) {
                    case "task-started" -> taskStartedLatch.countDown();
                    case "result-generated" -> {
                        Map<String, Object> sentence =
                                Json.asObject(Json.at(json, "payload", "output", "sentence"));
                        if (sentence == null) return;
                        if (Json.boolVal(sentence.get("heartbeat"), false)) return;
                        String textVal = Json.str(sentence.get("text"), "");
                        if (textVal.isBlank()) return;
                        if (Json.boolVal(sentence.get("sentence_end"), false)) {
                            sub.emit(TranscriptEvent.finalTranscript(textVal.strip()));
                        } else {
                            sub.emit(TranscriptEvent.partialTranscript(textVal.strip()));
                        }
                    }
                    case "task-finished" -> {
                        taskFinished = true;
                        doneLatch.countDown();
                    }
                    case "task-failed" -> {
                        errorRef.compareAndSet(null, WsClientSupport.taskFailedError(json));
                        WsClientSupport.countDownAll(taskStartedLatch, doneLatch);
                    }
                    default -> {
                        // 其它事件无需下发给转写结果流
                    }
                }
            }

            @Override
            void onClosed(int statusCode, String reason) {
                WsClientSupport.recordClose(
                        errorRef,
                        taskFinished,
                        false,
                        "Paraformer WS 连接关闭",
                        statusCode,
                        reason,
                        taskStartedLatch,
                        doneLatch);
            }

            @Override
            void onTransportError(Throwable error) {
                WsClientSupport.recordTransportError(
                        errorRef, sub, "Paraformer WS", error, taskStartedLatch, doneLatch);
            }
        }
    }

    private Map<String, Object> buildParameters() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("format", format);
        p.put("sample_rate", sampleRate);
        StreamingHttpSupport.mergeProtected(p, extraParameters, "format", "sample_rate");
        if (language != null) p.put("language_hints", List.of(language));
        return p;
    }

    private String runTaskJson(String taskId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("task_group", "audio");
        payload.put("task", "asr");
        payload.put("function", "recognition");
        payload.put("model", model);
        payload.put("parameters", buildParameters());
        // 官方网关强制校验 payload.input 字段存在，缺失会 task-failed
        payload.put("input", Map.of());
        return WsClientSupport.duplexActionJson("run-task", taskId, payload);
    }

    private void sendPcmBinary(
            WebSocket ws, SpeechSegment seg, int chunkBytes, BooleanSupplier stopped)
            throws Exception {
        byte[] pcm = seg.pcm();
        if (pcm.length == 0) return;
        byte[] pcmTarget =
                seg.sampleRate() == sampleRate
                        ? pcm
                        : AudioResampler.resample(pcm, seg.sampleRate(), sampleRate, 1);
        long startNs = System.nanoTime();
        long sentBytes = 0;
        for (int offset = 0;
                offset < pcmTarget.length && !stopped.getAsBoolean();
                offset += chunkBytes) {
            int len = Math.min(chunkBytes, pcmTarget.length - offset);
            ws.sendBinary(ByteBuffer.wrap(pcmTarget, offset, len), true)
                    .get(connectTimeout.toSeconds(), TimeUnit.SECONDS);
            if (realtimePacing) {
                sentBytes += len;
                long targetNs = startNs + sentBytes * 1_000_000_000L / (sampleRate * 2L);
                long sleepMs = (targetNs - System.nanoTime()) / 1_000_000L;
                if (sleepMs > 0) Thread.sleep(sleepMs);
            }
        }
    }

    @Override
    public boolean supportsStreamingSession() {
        return true;
    }

    /**
     * 打开复用一条 WebSocket 的流式会话：利用 DashScope 双工协议串行多任务能力，每轮切句用新 {@code task_id} 发 {@code run-task}，收到
     * {@code task-finished} 后才开启下一轮，避免每句重新建连握手。
     *
     * <p>注意官方协议约束：{@code task-failed} 后该连接不可复用（本会话随即关闭并通过 {@code onError} 通知）；{@code task-finished}
     * 后空闲约 60s 服务端会自动断连，下一轮开始前请检查 {@link StreamingAsrSession#isOpen()}。
     */
    @Override
    public StreamingAsrSession openStreamingSession(
            Consumer<TranscriptEvent> listener, Consumer<Throwable> onError) {
        Objects.requireNonNull(listener, "listener");
        if (!running) throw new IllegalStateException(name() + " 已关闭");
        SessionFrameListener frameListener = new SessionFrameListener();
        final WebSocket ws;
        try {
            ws =
                    WsClientSupport.connect(
                            httpClient,
                            endpoint,
                            WsClientSupport.buildHeaders(apiKey, workspaceId, false),
                            frameListener,
                            connectTimeout);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Paraformer WS 连接失败: " + WsClientSupport.errorSummary(e),
                    WsClientSupport.unwrap(e));
        }
        if (!running) {
            ws.abort();
            throw new IllegalStateException(name() + " 已关闭");
        }
        ParaformerSession session = new ParaformerSession(ws, listener, onError);
        frameListener.attach(session);
        openStreamingSessions.add(session);
        session.start();
        return session;
    }

    private static final class Turn {
        final String taskId = WsClientSupport.newTaskId();
        final CountDownLatch startedLatch = new CountDownLatch(1);
        final CountDownLatch finishedLatch = new CountDownLatch(1);
        final AtomicReference<Throwable> errorRef = new AtomicReference<>();
        final StringBuilder finals = new StringBuilder();
        String lastPartial = "";
        boolean taskFinished;
        boolean audioSent;
    }

    private final class ParaformerSession extends WsAsrSessionSupport {
        volatile Turn activeTurn;

        ParaformerSession(
                WebSocket ws, Consumer<TranscriptEvent> listener, Consumer<Throwable> onError) {
            super(ws, listener, onError, openStreamingSessions);
        }

        void start() {
            startWorker("tela-paraformer-ws-session");
        }

        void countDownTurnLatches() {
            Turn t = activeTurn;
            if (t != null) WsClientSupport.countDownAll(t.startedLatch, t.finishedLatch);
        }

        @Override
        protected void runLoop() throws Exception {
            int chunkBytes = Math.max(640, sampleRate * 2 / 10);
            Turn current = null;
            while (isOpen()) {
                Object cmd = pollCommand();
                if (cmd == null) continue;
                if (cmd instanceof PushCommand pc) {
                    if (current == null) {
                        current = startTurn();
                        if (current == null) return;
                    }
                    final Turn active = current;
                    sendPcmBinary(
                            ws,
                            pc.segment(),
                            chunkBytes,
                            () -> !isOpen() || active.errorRef.get() != null);
                    current.audioSent = true;
                    if (active.errorRef.get() != null) {
                        throw new IllegalStateException(
                                active.errorRef.get().getMessage(), active.errorRef.get());
                    }
                } else if (cmd instanceof EndCommand ec) {
                    if (current == null || !current.audioSent) {
                        completeFuture(ec.future(), "");
                        activeTurn = null;
                        current = null;
                        continue;
                    }
                    finishTurn(current, ec.future());
                    activeTurn = null;
                    current = null;
                }
            }
        }

        private Turn startTurn() throws Exception {
            Turn t = new Turn();
            activeTurn = t;
            ws.sendText(runTaskJson(t.taskId), true)
                    .get(connectTimeout.getSeconds(), TimeUnit.SECONDS);
            boolean started = t.startedLatch.await(connectTimeout.toSeconds(), TimeUnit.SECONDS);
            if (!isOpen()) return null;
            if (t.errorRef.get() != null) {
                throw new IllegalStateException(
                        "Paraformer WS 启动失败: " + t.errorRef.get().getMessage(), t.errorRef.get());
            }
            if (!started) {
                throw new IllegalStateException("Paraformer WS 等待 task-started 超时");
            }
            return t;
        }

        private void finishTurn(Turn t, CompletableFuture<String> future) throws Exception {
            Map<String, Object> finPayload = Map.of("input", Map.of());
            ws.sendText(WsClientSupport.duplexActionJson("finish-task", t.taskId, finPayload), true)
                    .get(connectTimeout.getSeconds(), TimeUnit.SECONDS);
            boolean finished = t.finishedLatch.await(timeoutSeconds, TimeUnit.SECONDS);
            if (!isOpen()) return;
            if (t.errorRef.get() != null) {
                throw new IllegalStateException(
                        "Paraformer WS 识别失败: " + t.errorRef.get().getMessage(), t.errorRef.get());
            }
            if (!finished || !t.taskFinished) {
                throw new IllegalStateException("Paraformer WS 等待 task-finished 超时或连接关闭");
            }
            boolean hadFinal = t.finals.length() > 0;
            String text = (hadFinal ? t.finals.toString() : t.lastPartial).strip();
            if (!hadFinal) {
                emitTranscript(TranscriptEvent.finalTranscript(text));
            }
            completeFuture(future, text);
        }
    }

    private final class SessionFrameListener extends WsClientSupport.FrameListener {
        private volatile ParaformerSession session;

        void attach(ParaformerSession s) {
            this.session = s;
        }

        @Override
        void onOpenFrame(WebSocket ws) {
            // 会话级连接建立后由 worker 按切句需求发 run-task
        }

        @Override
        void onTextFrame(WebSocket ws, String text) {
            ParaformerSession s = session;
            if (s == null || !s.isOpen()) return;
            Map<String, Object> json = Json.tryParseObject(text);
            if (json == null) return;
            Turn t = s.activeTurn;
            String event = Json.strAt(json, "", "header", "event");
            String frameTaskId = Json.strAt(json, null, "header", "task_id");
            // 迟到旧任务帧按 task_id 过滤，防止串入新一轮
            if (t == null || (frameTaskId != null && !frameTaskId.equals(t.taskId))) return;
            switch (event) {
                case "task-started" -> t.startedLatch.countDown();
                case "result-generated" -> {
                    Map<String, Object> sentence =
                            Json.asObject(Json.at(json, "payload", "output", "sentence"));
                    if (sentence == null || Json.boolVal(sentence.get("heartbeat"), false)) return;
                    String textVal = Json.str(sentence.get("text"), "");
                    if (textVal.isBlank()) return;
                    String stripped = textVal.strip();
                    if (Json.boolVal(sentence.get("sentence_end"), false)) {
                        t.finals.append(stripped);
                        s.emitTranscript(TranscriptEvent.finalTranscript(stripped));
                    } else {
                        t.lastPartial = stripped;
                        s.emitTranscript(TranscriptEvent.partialTranscript(stripped));
                    }
                }
                case "task-finished" -> {
                    t.taskFinished = true;
                    t.finishedLatch.countDown();
                }
                case "task-failed" -> {
                    Throwable err = WsClientSupport.taskFailedError(json);
                    t.errorRef.compareAndSet(null, err);
                    s.countDownTurnLatches();
                    s.failSession(err);
                }
                default -> {
                    // 其它事件无需下发给转写结果回调
                }
            }
        }

        @Override
        void onClosed(int statusCode, String reason) {
            ParaformerSession s = session;
            if (s == null || !s.isOpen()) return;
            if (statusCode == WebSocket.NORMAL_CLOSURE) {
                s.close();
                return;
            }
            s.countDownTurnLatches();
            s.failSession(
                    new IllegalStateException(
                            "Paraformer WS 连接关闭: code=" + statusCode + ", reason=" + reason));
        }

        @Override
        void onTransportError(Throwable error) {
            ParaformerSession s = session;
            if (s == null || !s.isOpen()) return;
            s.countDownTurnLatches();
            s.failSession(
                    new IllegalStateException(
                            "Paraformer WS 异常: " + WsClientSupport.errorSummary(error),
                            WsClientSupport.unwrap(error)));
        }
    }

    @Override
    public String name() {
        return "dashscope-ws-asr";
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
