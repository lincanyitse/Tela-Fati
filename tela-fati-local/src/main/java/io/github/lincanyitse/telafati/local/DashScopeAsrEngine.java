package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.asr.StreamingAsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.audio.WavFile;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.local.SseEventReader.SseEvent;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.StringResponse;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.function.BooleanSupplier;

/**
 * 阿里云百炼 Qwen3-ASR HTTP 识别客户端（默认模型 {@code qwen3-asr-flash}），走百炼 OpenAI 兼容端点 {@code
 * /compatible-mode/v1/chat/completions}，音频以 {@code data:audio/wav;base64,...} Data URI 放在 {@code
 * input_audio} 中直接上传（无需公网 OSS URL）。
 *
 * <p>支持非流式（{@code stream:false}，供 {@code VoicePipeline} 逐句识别）与 SSE 文本流式（{@code stream:true}，
 * 逐段发送增量累计快照 {@code PARTIAL_TRANSCRIPT}，段末发 {@code FINAL_TRANSCRIPT}）。注意这是“VAD 切句后上传整段音频、文本流式返回”，
 * 若需边录边传真正的音频流式上行，请使用 {@link QwenRealtimeAsrEngine}（WebSocket）。
 */
public final class DashScopeAsrEngine implements StreamingAsrEngine {

    /** 默认百炼 OpenAI 兼容根地址。 */
    public static final String DEFAULT_BASE_URL =
            "https://dashscope.aliyuncs.com/compatible-mode/v1";

    /** 默认模型 ID。 */
    public static final String DEFAULT_MODEL = "qwen3-asr-flash";

    /** Base64 编码后官方限制 10MB（此处预留余量按编码后长度校验）。 */
    private static final int MAX_BASE64_CHARS = 10_000_000;

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final String language;
    private final boolean enableItn;
    private final Map<String, Object> defaultExtraBody;
    private final Duration requestTimeout;
    private final Set<PushSubscription<TelaFatiEvent>> activeSessions =
            ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建 DashScope Qwen3-ASR 引擎。
     *
     * @param baseUrl OpenAI 兼容根地址（默认 {@code https://dashscope.aliyuncs.com/compatible-mode/v1}）
     * @param apiKey 百炼 API Key
     * @param model 模型 ID（默认 {@code qwen3-asr-flash}）
     */
    public DashScopeAsrEngine(String baseUrl, String apiKey, String model) {
        this(
                baseUrl,
                apiKey,
                model,
                null,
                true,
                Map.of(),
                StreamingHttpSupport.newHttpClient(null),
                Duration.ofMinutes(2));
    }

    /**
     * 创建 DashScope Qwen3-ASR 引擎（完整参数）。
     *
     * @param baseUrl OpenAI 兼容根地址
     * @param apiKey 百炼 API Key
     * @param model 模型 ID
     * @param language 语种提示（如 {@code "zh"}、{@code "en"}，null 表示自动识别）
     * @param enableItn 是否启用逆文本规范化（标点/数字格式化，默认 true）
     * @param defaultExtraBody 附加顶层请求字段（如其它官方参数，不会覆盖 {@code model}/{@code messages}/{@code
     *     asr_options}）
     * @param httpClient HTTP 客户端
     * @param requestTimeout 单次请求超时
     */
    public DashScopeAsrEngine(
            String baseUrl,
            String apiKey,
            String model,
            String language,
            boolean enableItn,
            Map<String, Object> defaultExtraBody,
            HttpClient httpClient,
            Duration requestTimeout) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = apiKey;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
        this.language = language == null || language.isBlank() ? null : language.strip();
        this.enableItn = enableItn;
        this.defaultExtraBody =
                defaultExtraBody == null ? Map.of() : new LinkedHashMap<>(defaultExtraBody);
        this.requestTimeout = requestTimeout != null ? requestTimeout : Duration.ofMinutes(2);
        this.endpoint = StreamingHttpSupport.resolveEndpoint(baseUrl, "/v1", "/chat/completions");
    }

    @Override
    public String transcribe(SpeechSegment segment) {
        Objects.requireNonNull(segment, "segment");
        if (!running) throw new IllegalStateException(name() + " 已关闭");
        if (segment.pcm().length == 0) return "";
        String payload = buildPayload(segment, false);
        HttpRequest request =
                StreamingHttpSupport.baseRequest(endpoint, requestTimeout, apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();
        try {
            HttpResponse<String> response =
                    httpClient.send(
                            request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String body = response.body();
            if (response.statusCode() != 200) {
                throw new IllegalStateException(
                        StreamingHttpSupport.describeHttpError(
                                "DashScope ASR", response.statusCode(), body));
            }
            return extractNonStreamText(Json.tryParseObject(body)).strip();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("DashScope ASR 请求被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("DashScope ASR 网络请求失败: " + e.getMessage(), e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>覆写为 {@code sendAsync} 异步请求：超时到期或 {@code cancelled} 返回 true 时取消在途 exchange 立即中止底层连接； 旧
     * {@link #transcribe(SpeechSegment)} 仍走配置 {@code timeout-seconds} 的同步请求。
     */
    @Override
    public String transcribe(SpeechSegment segment, Duration timeout, BooleanSupplier cancelled) {
        Objects.requireNonNull(segment, "segment");
        if (!running) throw new IllegalStateException(name() + " 已关闭");
        if (segment.pcm().length == 0) return "";
        Objects.requireNonNull(timeout, "timeout");
        String payload = buildPayload(segment, false);
        HttpRequest request =
                StreamingHttpSupport.baseRequest(endpoint, timeout, apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();
        StringResponse response =
                StreamingHttpSupport.sendCancellableString(
                        httpClient, request, timeout, cancelled, "DashScope ASR");
        String body = response.body();
        if (response.statusCode() != 200) {
            throw new IllegalStateException(
                    StreamingHttpSupport.describeHttpError(
                            "DashScope ASR", response.statusCode(), body));
        }
        return extractNonStreamText(Json.tryParseObject(body)).strip();
    }

    @Override
    public Flow.Publisher<TelaFatiEvent> transcribe(Flow.Publisher<SpeechSegment> segments) {
        Objects.requireNonNull(segments, "segments");
        return subscriber -> {
            PushSubscription<TelaFatiEvent> sub =
                    new PushSubscription<>(subscriber, activeSessions);
            SegmentInbox inbox = new SegmentInbox(sub);
            subscriber.onSubscribe(sub);
            if (sub.isTerminated()) return;
            if (!running) {
                sub.fail(new IllegalStateException(name() + " 已关闭"));
                return;
            }
            try {
                segments.subscribe(inbox.subscriber());
            } catch (RuntimeException e) {
                sub.fail(e);
                return;
            }
            sub.start(
                    "tela-dashscope-asr",
                    () -> {
                        while (!sub.isTerminated() && running) {
                            Object item = inbox.poll();
                            if (item == null) continue;
                            if (item == SegmentInbox.END) {
                                sub.complete();
                                return;
                            }
                            if (item instanceof SegmentInbox.ErrorSignal es) {
                                sub.fail(es.error());
                                return;
                            }
                            if (item instanceof SpeechSegment seg) {
                                if (seg.pcm().length > 0) streamOneSegment(sub, seg);
                                inbox.requestNext();
                            }
                        }
                    });
        };
    }

    private void streamOneSegment(PushSubscription<TelaFatiEvent> sub, SpeechSegment segment)
            throws Exception {
        HttpRequest request =
                StreamingHttpSupport.baseRequest(endpoint, requestTimeout, apiKey)
                        .header("Accept", "text/event-stream")
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        buildPayload(segment, true), StandardCharsets.UTF_8))
                        .build();
        InputStream body =
                StreamingHttpSupport.openCheckedStream(httpClient, request, sub, "DashScope ASR");
        if (body == null) return;

        StringBuilder full = new StringBuilder();
        try (body) {
            SseEventReader reader = new SseEventReader(body);
            SseEvent event;
            while (!sub.isCancelled() && (event = reader.next()) != null) {
                String data = event.data().strip();
                if (data.isEmpty()) continue;
                if ("[DONE]".equals(data)) break;
                Map<String, Object> json = Json.tryParseObject(data);
                if (json == null) continue;
                if (StreamingHttpSupport.isBusinessErrorCode(json.get("code"))) {
                    sub.fail(
                            new IllegalStateException(
                                    StreamingHttpSupport.describeStreamError(
                                            "DashScope ASR", json, data)));
                    return;
                }
                Object deltaObj = Json.at(json, "choices", "0", "delta", "content");
                String piece = Json.str(deltaObj, null);
                if (piece != null && !piece.isEmpty()) {
                    full.append(piece);
                    sub.emit(TranscriptEvent.partialTranscript(full.toString()));
                }
            }
        }
        if (!sub.isCancelled()) {
            sub.emit(TranscriptEvent.finalTranscript(full.toString().strip()));
        }
    }

    private String buildPayload(SpeechSegment segment, boolean stream) {
        byte[] pcm = segment.pcm();
        if ((pcm.length & 1) != 0) throw new IllegalArgumentException("PCM16 字节数必须为偶数");
        byte[] wav = WavFile.toBytes(pcm, segment.sampleRate(), 1);
        String b64 = Base64.getEncoder().encodeToString(wav);
        if (b64.length() > MAX_BASE64_CHARS) {
            throw new IllegalArgumentException("音频过大：Base64 编码后超过 10MB 官方上限，请先经 VAD 切分为短句再识别");
        }
        Map<String, Object> inputAudio = new LinkedHashMap<>();
        inputAudio.put("data", "data:audio/wav;base64," + b64);
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("type", "input_audio");
        part.put("input_audio", inputAudio);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", List.of(part));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", List.of(message));
        payload.put("stream", stream);
        Map<String, Object> asrOptions = new LinkedHashMap<>();
        if (language != null) asrOptions.put("language", language);
        asrOptions.put("enable_itn", enableItn);
        payload.put("asr_options", asrOptions);

        StreamingHttpSupport.mergeProtected(
                payload, defaultExtraBody, "model", "messages", "stream", "asr_options");
        return Json.stringify(payload);
    }

    private static String extractNonStreamText(Map<String, Object> json) {
        if (json == null) return "";
        Object content = Json.at(json, "choices", "0", "message", "content");
        return extractTextContent(content);
    }

    static String extractTextContent(Object content) {
        if (content instanceof String s) {
            String t = s.strip();
            if (t.startsWith("{")) {
                Map<String, Object> nested = Json.tryParseObject(t);
                if (nested != null && nested.get("text") instanceof String nt) return nt;
            }
            return s;
        }
        if (content instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object item : list) {
                if (item instanceof String is) sb.append(is);
                else if (item instanceof Map<?, ?> m) {
                    Object tx = m.get("text");
                    if (tx instanceof String ts) sb.append(ts);
                }
            }
            return sb.toString();
        }
        return "";
    }

    @Override
    public String name() {
        return "dashscope-asr";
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
