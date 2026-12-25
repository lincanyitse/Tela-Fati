package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.Pcm16Aligner;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 千问 Qwen-TTS 实时语音合成 WebSocket 客户端（默认模型 {@code qwen3-tts-flash-realtime}，端点 {@code
 * /api-ws/v1/realtime?model=...}，兼容 {@code qwen3-tts-instruct-flash-realtime} 等 Realtime 协议模型）。 纯
 * JDK 内置 {@link WebSocket} + 自研 {@link Json} 实现，零第三方 WS/JSON/SDK 依赖。
 *
 * <p>每次 {@link #synthesizeStream} 调用建立一条独立 WebSocket 会话（与句级分句合成天然一一对应，打断时可立即 {@code ws.abort()}）：
 *
 * <ol>
 *   <li>{@code onOpen} 发送 {@code session.update}（{@code mode}、{@code voice}、{@code
 *       language_type}、{@code response_format}、{@code sample_rate} 等），等待 {@code session.updated}
 *       确认；
 *   <li>发送 {@code input_text_buffer.append} -> {@code input_text_buffer.commit} -> {@code
 *       session.finish}；
 *   <li>服务端 {@code response.audio.delta}（{@code delta} Base64）逐帧实时解码下发，收到 {@code session.finished}
 *       后 {@code onComplete}。{@code error} 事件或握手失败走一次 {@code onError}。
 * </ol>
 */
public final class QwenRealtimeTtsEngine implements StreamingTtsEngine {

    /** 默认百炼 WebSocket 根地址。 */
    public static final String DEFAULT_WS_BASE = "wss://dashscope.aliyuncs.com";

    /** 默认模型 ID。 */
    public static final String DEFAULT_MODEL = "qwen3-tts-flash-realtime";

    /** 默认音色。 */
    public static final String DEFAULT_VOICE = "Cherry";

    private static final String DEFAULT_WS_PATH = "/api-ws/v1/realtime";

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final String voice;
    private final String mode;
    private final String languageType;
    private final String responseFormat;
    private final int sampleRate;
    private final String instructions;
    private final Map<String, Object> extraSession;
    private final String workspaceId;
    private final Duration connectTimeout;
    private final long timeoutSeconds;
    private final Set<PushSubscription<byte[]>> activeSessions = ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建 Qwen 实时 TTS WebSocket 引擎（默认 24kHz 裸 PCM16、Cherry 音色、commit 模式）。
     *
     * @param baseUrl WS 根地址或完整地址（如 {@code wss://dashscope.aliyuncs.com/api-ws/v1/realtime}）
     * @param apiKey 百炼 API Key（必填）
     * @param model 模型 ID（null 用 {@link #DEFAULT_MODEL}）
     * @param voice 音色（null 用 {@link #DEFAULT_VOICE}）
     */
    public QwenRealtimeTtsEngine(String baseUrl, String apiKey, String model, String voice) {
        this(
                baseUrl,
                apiKey,
                model,
                voice,
                "commit",
                "Auto",
                "pcm",
                24000,
                null,
                Map.of(),
                null,
                StreamingHttpSupport.newHttpClient(null),
                15,
                120);
    }

    /**
     * 创建 Qwen 实时 TTS WebSocket 引擎（完整参数）。
     *
     * @param baseUrl WS 根地址（可只给域名或给完整 WS 路径）
     * @param apiKey 百炼 API Key（必填）
     * @param model 模型 ID
     * @param voice 音色
     * @param mode {@code "commit"}（默认，客户端显式 commit 触发最低延迟）或 {@code "server_commit"}
     * @param languageType 语种（{@code Auto}/{@code Chinese}/{@code English} 等，默认 {@code Auto}）
     * @param responseFormat {@code "pcm"}（默认，映射 outputEncoding=pcm16）或 {@code "mp3"}（映射 mp3）
     * @param sampleRate 输出采样率（官方支持 8000/16000/24000/48000，默认 24000）
     * @param instructions 语气/风格指令（非空写入 {@code session.instructions}，仅 instruct 模型支持时配置）
     * @param extraSession 合并进 {@code session} 的额外字段（如 {@code speech_rate}、{@code volume}、{@code
     *     pitch_rate}）
     * @param workspaceId 百炼业务空间 ID（可空，发送 {@code X-DashScope-WorkSpace} 头）
     * @param httpClient HTTP 客户端
     * @param connectTimeoutSeconds 连接与 session.updated 超时秒数
     * @param timeoutSeconds 合成会话总超时秒数
     */
    public QwenRealtimeTtsEngine(
            String baseUrl,
            String apiKey,
            String model,
            String voice,
            String mode,
            String languageType,
            String responseFormat,
            int sampleRate,
            String instructions,
            Map<String, Object> extraSession,
            String workspaceId,
            HttpClient httpClient,
            long connectTimeoutSeconds,
            long timeoutSeconds) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException(
                    "Qwen 实时 TTS WebSocket 需要 api-key（百炼 API Key），请设置 tela.fati.providers.<name>.api-key");
        }
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = apiKey.strip();
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
        this.voice = voice == null || voice.isBlank() ? DEFAULT_VOICE : voice.strip();
        this.mode = mode == null || mode.isBlank() ? "commit" : mode.strip();
        this.languageType =
                languageType == null || languageType.isBlank() ? "Auto" : languageType.strip();
        String fmt =
                responseFormat == null || responseFormat.isBlank()
                        ? "pcm"
                        : responseFormat.strip().toLowerCase(Locale.ROOT);
        if (!"pcm".equals(fmt) && !"mp3".equals(fmt)) {
            throw new IllegalArgumentException(
                    "Qwen 实时 TTS response-format 支持 pcm 或 mp3，当前为: " + responseFormat);
        }
        this.responseFormat = fmt;
        this.sampleRate = sampleRate > 0 ? sampleRate : 24000;
        this.instructions = instructions == null || instructions.isBlank() ? null : instructions;
        this.extraSession = extraSession == null ? Map.of() : new LinkedHashMap<>(extraSession);
        this.workspaceId = workspaceId;
        long ct = connectTimeoutSeconds > 0 ? connectTimeoutSeconds : 15;
        this.connectTimeout = Duration.ofSeconds(ct);
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : 120;
        this.endpoint =
                StreamingHttpSupport.resolveWebSocketEndpoint(
                        baseUrl, DEFAULT_WS_BASE, DEFAULT_WS_PATH, this.model);
    }

    @Override
    public Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options) {
        Objects.requireNonNull(text, "text");
        return subscriber -> {
            PushSubscription<byte[]> sub = new PushSubscription<>(subscriber, activeSessions);
            subscriber.onSubscribe(sub);
            if (sub.isTerminated()) return;
            if (!running) {
                sub.fail(new IllegalStateException(name() + " 已关闭"));
                return;
            }
            Map<String, Object> sessionConfig = buildSessionConfig(options);
            sub.start("tela-qwen-tts-ws", () -> run(sub, text, sessionConfig));
        };
    }

    private Map<String, Object> buildSessionConfig(Map<String, Object> options) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("voice", voice);
        s.put("mode", mode);
        s.put("language_type", languageType);
        s.put("response_format", responseFormat);
        s.put("sample_rate", sampleRate);
        if (instructions != null) s.put("instructions", instructions);
        // 优先级：构造默认 → extra-session（保护输出格式与采样率元数据）→ 单次 options 非空覆盖
        StreamingHttpSupport.mergeProtected(s, extraSession, "sample_rate", "response_format");

        String optVoice = StreamingHttpSupport.optionString(options, "voice", null);
        if (optVoice != null) s.put("voice", optVoice);
        String optMode = StreamingHttpSupport.optionString(options, "mode", null);
        if (optMode != null) s.put("mode", optMode);
        String optLang =
                StreamingHttpSupport.optionStringAny(
                        options, null, "language_type", "languageType");
        if (optLang != null) s.put("language_type", optLang);
        Object rateOpt = StreamingHttpSupport.optionAny(options, "speech_rate", "speed");
        if (rateOpt instanceof Number n) s.put("speech_rate", n.doubleValue());
        Object pitchOpt = StreamingHttpSupport.optionAny(options, "pitch_rate");
        if (pitchOpt instanceof Number n) s.put("pitch_rate", n.doubleValue());
        String instr = StreamingHttpSupport.optionString(options, "instructions", null);
        if (instr != null) s.put("instructions", instr);
        return s;
    }

    private void run(PushSubscription<byte[]> sub, String text, Map<String, Object> sessionConfig)
            throws Exception {
        TtsFrameListener listener =
                new TtsFrameListener(sub, sessionConfig, "pcm".equals(responseFormat));
        Map<String, String> headers = WsClientSupport.buildHeaders(apiKey, workspaceId, false);
        AtomicReference<WebSocket> wsRef = new AtomicReference<>();
        StreamingHttpSupport.bindWsAbort(sub, wsRef);
        final WebSocket ws =
                WsClientSupport.connect(httpClient, endpoint, headers, listener, connectTimeout);
        wsRef.set(ws);
        try {
            if (sub.isTerminated()) {
                ws.abort();
                return;
            }
            boolean updated =
                    listener.sessionUpdatedLatch.await(
                            connectTimeout.toSeconds(), TimeUnit.SECONDS);
            if (sub.isTerminated()) return;
            if (listener.errorRef.get() != null) {
                sub.fail(listener.errorRef.get());
                return;
            }
            if (!updated) {
                sub.fail(new IllegalStateException("Qwen 实时 TTS 等待 session.updated 超时"));
                return;
            }

            CompletableFuture<WebSocket> chain =
                    ws.sendText(
                            WsClientSupport.realtimeEventJson(
                                    "input_text_buffer.append", Map.of("text", text)),
                            true);
            if (!text.isBlank()) {
                chain =
                        chain.thenCompose(ignored ->
                                ws.sendText(
                                        WsClientSupport.realtimeEventJson(
                                                "input_text_buffer.commit", Map.of()),
                                        true));
            }
            chain.thenCompose(ignored ->
                            ws.sendText(
                                    WsClientSupport.realtimeEventJson("session.finish", null),
                                    true))
                    .get(timeoutSeconds, TimeUnit.SECONDS);

            boolean finished = listener.finishedLatch.await(timeoutSeconds, TimeUnit.SECONDS);
            if (sub.isTerminated()) return;
            if (listener.errorRef.get() != null) {
                sub.fail(listener.errorRef.get());
                return;
            }
            if (!finished) {
                sub.fail(new IllegalStateException("Qwen 实时 TTS 等待 session.finished 超时"));
                return;
            }
            if (!listener.audioReceived && !text.isBlank()) {
                sub.fail(
                        new IllegalStateException(
                                "Qwen 实时 TTS 未返回任何音频数据（请检查 model、voice 与 API Key 地域是否匹配）"));
                return;
            }
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            sub.complete();
        } catch (Exception e) {
            ws.abort();
            throw e;
        }
    }

    private static final class TtsFrameListener extends WsClientSupport.FrameListener {
        private final PushSubscription<byte[]> sub;
        private final Map<String, Object> sessionConfig;
        private final boolean pcmMode;
        private final CountDownLatch sessionUpdatedLatch = new CountDownLatch(1);
        private final CountDownLatch finishedLatch = new CountDownLatch(1);
        private final AtomicReference<Throwable> errorRef = new AtomicReference<>();
        private final Pcm16Aligner aligner = new Pcm16Aligner();
        private volatile boolean audioReceived;
        private volatile boolean finishedFlag;

        TtsFrameListener(
                PushSubscription<byte[]> sub, Map<String, Object> sessionConfig, boolean pcmMode) {
            this.sub = sub;
            this.sessionConfig = sessionConfig;
            this.pcmMode = pcmMode;
        }

        @Override
        void onOpenFrame(WebSocket ws) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("session", sessionConfig);
            ws.sendText(WsClientSupport.realtimeEventJson("session.update", fields), true);
        }

        @Override
        void onTextFrame(WebSocket ws, String text) {
            Map<String, Object> json = Json.tryParseObject(text);
            if (json == null || sub.isTerminated()) return;
            String type = Json.str(json.get("type"), "");
            switch (type) {
                case "session.updated" -> sessionUpdatedLatch.countDown();
                case "response.audio.delta" -> {
                    String delta = Json.str(json.get("delta"), null);
                    if (delta != null && !delta.isEmpty()) {
                        byte[] raw = Base64.getDecoder().decode(delta);
                        byte[] out = pcmMode ? aligner.feed(raw) : raw;
                        if (out.length > 0) {
                            audioReceived = true;
                            sub.emit(out);
                        }
                    }
                }
                case "session.finished" -> {
                    finishedFlag = true;
                    finishedLatch.countDown();
                }
                case "error" -> {
                    errorRef.compareAndSet(
                            null,
                            new IllegalStateException(
                                    StreamingHttpSupport.describeStreamError(
                                            "Qwen 实时 TTS", json, "服务端 error 事件")));
                    WsClientSupport.countDownAll(sessionUpdatedLatch, finishedLatch);
                }
                default -> {
                    // session.created、response.created、audio.done、response.done 等无需下发音频
                }
            }
        }

        @Override
        void onClosed(int statusCode, String reason) {
            WsClientSupport.recordClose(
                    errorRef,
                    finishedFlag,
                    true,
                    "Qwen 实时 TTS WebSocket 异常关闭",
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
                    "Qwen 实时 TTS WebSocket",
                    error,
                    sessionUpdatedLatch,
                    finishedLatch);
        }
    }

    @Override
    public String outputEncoding() {
        return "pcm".equals(responseFormat) ? "pcm16" : "mp3";
    }

    @Override
    public int outputSampleRate() {
        return sampleRate;
    }

    @Override
    public String name() {
        return "dashscope-realtime-tts";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        running = false;
        StreamingHttpSupport.cancelAll(activeSessions);
    }
}
