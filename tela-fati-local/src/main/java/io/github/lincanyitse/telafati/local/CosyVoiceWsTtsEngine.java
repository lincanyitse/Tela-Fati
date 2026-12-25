package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.Pcm16Aligner;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 阿里云百炼 CosyVoice WebSocket 实时语音合成客户端（DashScope 双工协议 {@code /api-ws/v1/inference}， {@code
 * function="SpeechSynthesizer"}）。 纯 JDK 内置 {@link WebSocket} + 自研 {@link Json} 实现，零第三方依赖。
 *
 * <p>流程（官方 duplex 协议）：
 *
 * <ol>
 *   <li>文本帧 {@code run-task}（{@code task_group:"audio", task:"tts",
 *       function:"SpeechSynthesizer"}，同一次任务使用同一个 32 位 {@code task_id}）；
 *   <li>收到服务端 {@code task-started} 后发送一条 {@code continue-task}（{@code payload.input.text}）与 {@code
 *       finish-task}；
 *   <li>通过 WebSocket <b>二进制帧</b>接收音频流实时下发，收到 {@code task-finished} 完成；{@code task-failed} 或握手 401 走
 *       {@code onError}。
 * </ol>
 *
 * <p>默认请求 {@code format="pcm"} 输出裸 PCM16（无压缩解码延迟），也可配置 {@code format: "mp3"} 输出 MP3 流（配合 {@link
 * PcmTtsEngine} 解码）。
 */
public final class CosyVoiceWsTtsEngine implements StreamingTtsEngine {

    /** 默认 DashScope WebSocket 根地址。 */
    public static final String DEFAULT_WS_BASE = "wss://dashscope.aliyuncs.com";

    /** 默认模型 ID。 */
    public static final String DEFAULT_MODEL = "cosyvoice-v3-flash";

    /** 默认音色（适配 cosyvoice-v3 系模型；其它版本可配 voice 如 longxiaochun_v2）。 */
    public static final String DEFAULT_VOICE = "longanyang";

    private static final String DEFAULT_WS_PATH = "/api-ws/v1/inference";

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final String voice;
    private final String format;
    private final int sampleRate;
    private final int volume;
    private final double rate;
    private final double pitch;
    private final boolean enableSsml;
    private final Map<String, Object> extraParameters;
    private final String workspaceId;
    private final Duration connectTimeout;
    private final long timeoutSeconds;
    private final Set<PushSubscription<byte[]>> activeSessions = ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建 CosyVoice WebSocket TTS 引擎（默认 {@code cosyvoice-v3-flash}、裸 PCM16 24kHz）。
     *
     * @param baseUrl WS 根地址（如 {@code wss://dashscope.aliyuncs.com} 或带 Workspace 的专属域名，支持 {@code
     *     https://} 自动转换）
     * @param apiKey 百炼 API Key（必填）
     * @param model 模型 ID（如 {@code cosyvoice-v3-flash}、{@code cosyvoice-v2}）
     * @param voice 音色（如 {@code longanyang}、{@code longxiaochun_v2}）
     */
    public CosyVoiceWsTtsEngine(String baseUrl, String apiKey, String model, String voice) {
        this(
                baseUrl,
                apiKey,
                model,
                voice,
                "pcm",
                24000,
                50,
                1.0,
                1.0,
                false,
                Map.of(),
                null,
                StreamingHttpSupport.newHttpClient(null),
                15,
                120);
    }

    /**
     * 创建 CosyVoice WebSocket TTS 引擎（完整参数）。
     *
     * @param baseUrl WS 根地址（路径为空、{@code /v1}、{@code /api/v1} 时自动补 {@code /api-ws/v1/inference}）
     * @param apiKey 百炼 API Key
     * @param model 模型 ID
     * @param voice 音色
     * @param format 输出格式：{@code "pcm"}（默认）或 {@code "mp3"}
     * @param sampleRate 采样率（默认 24000，旧版模型如需 22050 可显式配置）
     * @param volume 音量 0-100（默认 50）
     * @param rate 语速倍率（默认 1.0）
     * @param pitch 音调倍率（默认 1.0）
     * @param enableSsml 是否启用 SSML 文本解析（默认 false）
     * @param extraParameters 额外合并进 {@code payload.parameters} 的参数（如 {@code instruction} 等）
     * @param workspaceId 百炼业务空间 ID（可空）
     * @param httpClient HTTP 客户端
     * @param connectTimeoutSeconds 连接与任务启动超时秒数
     * @param timeoutSeconds 合成任务总超时秒数
     */
    public CosyVoiceWsTtsEngine(
            String baseUrl,
            String apiKey,
            String model,
            String voice,
            String format,
            int sampleRate,
            int volume,
            double rate,
            double pitch,
            boolean enableSsml,
            Map<String, Object> extraParameters,
            String workspaceId,
            HttpClient httpClient,
            long connectTimeoutSeconds,
            long timeoutSeconds) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException(
                    "CosyVoice WebSocket TTS 需要 api-key（百炼 API Key），请设置 tela.fati.providers.<name>.api-key");
        }
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = apiKey.strip();
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
        this.voice = voice == null || voice.isBlank() ? DEFAULT_VOICE : voice.strip();
        String fmt =
                format == null || format.isBlank()
                        ? "pcm"
                        : format.strip().toLowerCase(Locale.ROOT);
        if (!"pcm".equals(fmt) && !"mp3".equals(fmt)) {
            throw new IllegalArgumentException("CosyVoice WS format 支持 pcm 或 mp3，当前为: " + format);
        }
        this.format = fmt;
        this.sampleRate = sampleRate > 0 ? sampleRate : 24000;
        this.volume = volume;
        this.rate = rate;
        this.pitch = pitch;
        this.enableSsml = enableSsml;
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
            Map<String, Object> params = buildParameters(options);
            sub.start("tela-cosyvoice-ws", () -> run(sub, text, params));
        };
    }

    private Map<String, Object> buildParameters(Map<String, Object> options) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("text_type", "PlainText");
        p.put("voice", voice);
        p.put("format", format);
        p.put("sample_rate", sampleRate);
        p.put("volume", volume);
        p.put("rate", rate);
        p.put("pitch", pitch);
        p.put("enable_ssml", enableSsml);
        StreamingHttpSupport.mergeProtected(p, extraParameters, "format", "sample_rate");
        String optVoice = StreamingHttpSupport.optionString(options, "voice", null);
        if (optVoice != null) p.put("voice", optVoice);
        return p;
    }

    private void run(PushSubscription<byte[]> sub, String text, Map<String, Object> params)
            throws Exception {
        String taskId = WsClientSupport.newTaskId();
        Map<String, Object> runPayload = new LinkedHashMap<>();
        runPayload.put("task_group", "audio");
        runPayload.put("task", "tts");
        runPayload.put("function", "SpeechSynthesizer");
        runPayload.put("model", model);
        runPayload.put("parameters", params);
        runPayload.put("input", Map.of());
        String runTaskJson = WsClientSupport.duplexActionJson("run-task", taskId, runPayload);
        String continueTaskJson =
                WsClientSupport.duplexActionJson(
                        "continue-task", taskId, Map.of("input", Map.of("text", text)));
        String finishTaskJson =
                WsClientSupport.duplexActionJson("finish-task", taskId, Map.of("input", Map.of()));

        DuplexTtsListener listener =
                new DuplexTtsListener(
                        sub, runTaskJson, continueTaskJson, finishTaskJson, "pcm".equals(format));
        Map<String, String> headers = WsClientSupport.buildHeaders(apiKey, workspaceId, false);
        AtomicReference<WebSocket> wsRef = new AtomicReference<>();
        StreamingHttpSupport.bindWsAbort(sub, wsRef);
        WebSocket ws =
                WsClientSupport.connect(httpClient, endpoint, headers, listener, connectTimeout);
        wsRef.set(ws);
        if (sub.isTerminated()) {
            ws.abort();
            return;
        }

        boolean started =
                listener.taskStartedLatch.await(connectTimeout.toSeconds(), TimeUnit.SECONDS);
        if (sub.isTerminated()) return;
        if (listener.errorRef.get() != null) {
            sub.fail(listener.errorRef.get());
            return;
        }
        if (!started) {
            sub.fail(new IllegalStateException("CosyVoice WS 等待 task-started 超时"));
            return;
        }

        boolean finished = listener.doneLatch.await(timeoutSeconds, TimeUnit.SECONDS);
        if (sub.isTerminated()) return;
        if (listener.errorRef.get() != null) {
            sub.fail(listener.errorRef.get());
            return;
        }
        if (!finished || !listener.taskFinished) {
            sub.fail(new IllegalStateException("CosyVoice WS 合成超时或连接提前结束"));
            return;
        }
        if (!listener.audioReceived && !text.isBlank()) {
            sub.fail(new IllegalStateException("CosyVoice WS 未返回任何音频数据（请检查 model、voice 与参数是否匹配）"));
            return;
        }
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        sub.complete();
    }

    private static final class DuplexTtsListener extends WsClientSupport.FrameListener {
        private final PushSubscription<byte[]> sub;
        private final String runTaskJson;
        private final String continueTaskJson;
        private final String finishTaskJson;
        private final boolean pcmMode;
        private final CountDownLatch taskStartedLatch = new CountDownLatch(1);
        private final CountDownLatch doneLatch = new CountDownLatch(1);
        private final AtomicReference<Throwable> errorRef = new AtomicReference<>();
        private final Pcm16Aligner aligner = new Pcm16Aligner();
        private volatile boolean taskFinished;
        private volatile boolean audioReceived;

        DuplexTtsListener(
                PushSubscription<byte[]> sub,
                String runTaskJson,
                String continueTaskJson,
                String finishTaskJson,
                boolean pcmMode) {
            this.sub = sub;
            this.runTaskJson = runTaskJson;
            this.continueTaskJson = continueTaskJson;
            this.finishTaskJson = finishTaskJson;
            this.pcmMode = pcmMode;
        }

        @Override
        void onOpenFrame(WebSocket ws) {
            ws.sendText(runTaskJson, true);
        }

        @Override
        void onTextFrame(WebSocket ws, String message) {
            Map<String, Object> json = Json.tryParseObject(message);
            if (json == null || sub.isTerminated()) return;
            String event = Json.strAt(json, "", "header", "event");
            switch (event) {
                case "task-started" -> {
                    taskStartedLatch.countDown();
                    ws.sendText(continueTaskJson, true)
                            .thenCompose(ignored -> ws.sendText(finishTaskJson, true))
                            .exceptionally(err -> {
                                onTransportError(err);
                                return null;
                            });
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
                    // result-generated 等 JSON 事件不含音频，音频走二进制通道
                }
            }
        }

        @Override
        void onBinaryFrame(WebSocket ws, byte[] bytes) {
            if (sub.isTerminated() || bytes.length == 0) return;
            byte[] out = pcmMode ? aligner.feed(bytes) : bytes;
            if (out.length > 0) {
                audioReceived = true;
                sub.emit(out);
            }
        }

        @Override
        void onClosed(int statusCode, String reason) {
            if (!taskFinished) {
                if (statusCode != WebSocket.NORMAL_CLOSURE) {
                    errorRef.compareAndSet(
                            null,
                            new IllegalStateException(
                                    "CosyVoice WS 异常关闭: code="
                                            + statusCode
                                            + ", reason="
                                            + reason));
                } else {
                    errorRef.compareAndSet(
                            null,
                            new IllegalStateException(
                                    "CosyVoice WS 在 task-finished 前被服务端关闭 (reason="
                                            + reason
                                            + ")"));
                }
            }
            WsClientSupport.countDownAll(taskStartedLatch, doneLatch);
        }

        @Override
        void onTransportError(Throwable error) {
            WsClientSupport.recordTransportError(
                    errorRef, sub, "CosyVoice WS", error, taskStartedLatch, doneLatch);
        }
    }

    @Override
    public String outputEncoding() {
        return "pcm".equals(format) ? "pcm16" : "mp3";
    }

    @Override
    public int outputSampleRate() {
        return sampleRate;
    }

    @Override
    public String name() {
        return "dashscope-ws-tts";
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
