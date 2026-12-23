package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.local.SseEventReader.SseEvent;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.Pcm16Aligner;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;

/**
 * 阿里云百炼语音合成 HTTP SSE 客户端（自研实现，头 {@code X-DashScope-SSE: enable}），统一输出裸 PCM16 流， 边收边解码 Base64 直接下发，
 * 忽略末帧 {@code output.audio.url}（不重复拉取整段 WAV）。
 *
 * <p>按模型自动选择两类官方端点（均可由 {@code endpointPath} 显式覆盖）：
 *
 * <ul>
 *   <li>{@code qwen3-tts*}（如 {@code qwen3-tts-flash}、{@code qwen3-tts-instruct-flash}）： {@code
 *       /api/v1/services/aigc/multimodal-generation/generation}，官方约定 {@code output.audio.data} 为
 *       24kHz 单声道裸 PCM16。
 *   <li>{@code cosyvoice*} / {@code qwen-audio*} 等： {@code
 *       /api/v1/services/audio/tts/SpeechSynthesizer}，请求 {@code input.format="pcm"} 与配置的 {@code
 *       sampleRate}（默认 24000）。
 * </ul>
 */
public final class DashScopeTtsEngine implements StreamingTtsEngine {

    /** 默认百炼 API 根地址。 */
    public static final String DEFAULT_BASE_URL = "https://dashscope.aliyuncs.com";

    /** 默认模型 ID。 */
    public static final String DEFAULT_MODEL = "qwen3-tts-flash";

    /** 默认音色（Qwen3-TTS 默认 Cherry）。 */
    public static final String DEFAULT_VOICE = "Cherry";

    private static final String MULTIMODAL_PATH =
            "/api/v1/services/aigc/multimodal-generation/generation";
    private static final String SYNTHESIZER_PATH = "/api/v1/services/audio/tts/SpeechSynthesizer";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(2);

    private final HttpClient httpClient;
    private final String apiKey;
    private final String model;
    private final String voice;
    private final String languageType;
    private final String endpointUrl;
    private final boolean multimodalProfile;
    private final int sampleRate;
    private final Map<String, Object> extraInput;
    private final Map<String, Object> extraBody;
    private final Duration requestTimeout;
    private final Set<PushSubscription<byte[]>> activeSessions = ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建 DashScope TTS 客户端（默认 {@code qwen3-tts-flash} + {@code Cherry}）。
     *
     * @param baseUrl API 根地址（如 {@code https://dashscope.aliyuncs.com}）
     * @param apiKey 百炼 API Key
     * @param model 模型 ID（决定默认端点类型）
     * @param voice 音色
     */
    public DashScopeTtsEngine(String baseUrl, String apiKey, String model, String voice) {
        this(
                baseUrl,
                apiKey,
                model,
                voice,
                "Auto",
                24000,
                null,
                null,
                Map.of(),
                Map.of(),
                StreamingHttpSupport.newHttpClient(null),
                DEFAULT_TIMEOUT);
    }

    /**
     * 创建 DashScope TTS 客户端（完整参数）。
     *
     * @param baseUrl API 根地址
     * @param apiKey 百炼 API Key
     * @param model 模型 ID
     * @param voice 音色
     * @param languageType 语种（如 {@code "Auto"}、{@code "Chinese"}，用于 Qwen3 系 {@code language_type}）
     * @param sampleRate SpeechSynthesizer 系请求采样率（Qwen3 系固定 24000）
     * @param endpointPath 自定义端点路径（以 {@code /} 开头拼到 base-url 后，或完整 {@code http(s)://} URL；null
     *     按模型自动选）
     * @param instructions 指令（非空时合并到 Qwen3 系 {@code input.instructions}，供 instruct 模型使用）
     * @param extraInput 额外合并进 {@code input} 的参数（可覆盖同键默认参数，但不含 {@code text} 保护之外的冲突项请谨慎）
     * @param extraBody 额外合并进请求体顶层的参数（保护 {@code model} 与 {@code input}）
     * @param httpClient HTTP 客户端
     * @param requestTimeout 单次请求超时
     */
    public DashScopeTtsEngine(
            String baseUrl,
            String apiKey,
            String model,
            String voice,
            String languageType,
            int sampleRate,
            String endpointPath,
            String instructions,
            Map<String, Object> extraInput,
            Map<String, Object> extraBody,
            HttpClient httpClient,
            Duration requestTimeout) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = apiKey;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
        this.voice = voice == null || voice.isBlank() ? DEFAULT_VOICE : voice.strip();
        this.languageType =
                languageType == null || languageType.isBlank() ? "Auto" : languageType.strip();
        this.sampleRate = sampleRate > 0 ? sampleRate : 24000;
        String m = this.model.toLowerCase(Locale.ROOT);
        this.multimodalProfile = m.startsWith("qwen3-tts");
        String path =
                endpointPath != null && !endpointPath.isBlank()
                        ? endpointPath.strip()
                        : (multimodalProfile ? MULTIMODAL_PATH : SYNTHESIZER_PATH);
        this.endpointUrl = resolveDashScopeUrl(baseUrl, path);
        Map<String, Object> mergedInput = new LinkedHashMap<>();
        if (instructions != null && !instructions.isBlank()) {
            mergedInput.put("instructions", instructions);
        }
        if (extraInput != null) mergedInput.putAll(extraInput);
        mergedInput.remove("text");
        this.extraInput = mergedInput;
        this.extraBody = extraBody == null ? Map.of() : new LinkedHashMap<>(extraBody);
        this.requestTimeout = requestTimeout != null ? requestTimeout : DEFAULT_TIMEOUT;
    }

    private static String resolveDashScopeUrl(String baseUrl, String path) {
        if (path.startsWith("http://") || path.startsWith("https://")) return path;
        String b = StreamingHttpSupport.stripTrailingSlash(baseUrl.strip());
        if (b.endsWith("/api/v1")) b = b.substring(0, b.length() - "/api/v1".length());
        String p = path.startsWith("/") ? path : "/" + path;
        return b + p;
    }

    @Override
    public Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options) {
        Objects.requireNonNull(text, "text");
        HttpRequest request = buildRequest(text, options);
        return subscriber -> {
            PushSubscription<byte[]> sub = new PushSubscription<>(subscriber, activeSessions);
            subscriber.onSubscribe(sub);
            if (sub.isCancelled()) return;
            if (!running) {
                sub.fail(new IllegalStateException(name() + " 已关闭"));
                return;
            }
            sub.start("tela-dashscope-tts", () -> runStream(sub, request, text));
        };
    }

    private HttpRequest buildRequest(String text, Map<String, Object> options) {
        String effectiveVoice = StreamingHttpSupport.optionString(options, "voice", voice);
        String lang =
                StreamingHttpSupport.optionStringAny(
                        options, languageType, "language_type", "languageType");
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("voice", effectiveVoice);
        if (multimodalProfile) {
            input.put("language_type", lang);
        } else {
            input.put("format", "pcm");
            input.put("sample_rate", sampleRate);
        }
        StreamingHttpSupport.mergeProtected(input, extraInput, "text");
        input.put("text", text);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("input", input);
        StreamingHttpSupport.mergeProtected(payload, extraBody, "model", "input");

        HttpRequest.Builder b =
                StreamingHttpSupport.baseRequest(URI.create(endpointUrl), requestTimeout, apiKey)
                        .header("X-DashScope-SSE", "enable")
                        .header("Accept", "text/event-stream")
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        Json.stringify(payload), StandardCharsets.UTF_8));
        return b.build();
    }

    private void runStream(PushSubscription<byte[]> sub, HttpRequest request, String text)
            throws Exception {
        InputStream body =
                StreamingHttpSupport.openCheckedStream(httpClient, request, sub, "DashScope TTS");
        if (body == null) return;

        Pcm16Aligner aligner = new Pcm16Aligner();
        boolean receivedAudio = false;
        try (body) {
            SseEventReader reader = new SseEventReader(body);
            SseEvent event;
            while (!sub.isCancelled() && (event = reader.next()) != null) {
                String data = event.data().strip();
                if (data.isEmpty()) continue;
                Map<String, Object> json = Json.tryParseObject(data);
                if (json == null) continue;
                if (StreamingHttpSupport.isBusinessErrorCode(json.get("code"))) {
                    sub.fail(
                            new IllegalStateException(
                                    StreamingHttpSupport.describeStreamError(
                                            "DashScope TTS", json, data)));
                    return;
                }
                String audioData = Json.strAt(json, null, "output", "audio", "data");
                if (audioData != null && !audioData.isEmpty()) {
                    byte[] pcm = Base64.getDecoder().decode(audioData);
                    byte[] aligned = aligner.feed(pcm);
                    if (aligned.length > 0) {
                        receivedAudio = true;
                        sub.emit(aligned);
                    }
                }
            }
        }
        if (sub.isCancelled()) return;
        if (!receivedAudio && !text.isBlank()) {
            sub.fail(
                    new IllegalStateException(
                            "DashScope TTS 未返回任何音频数据（请检查 model、voice 与 API Key 地域是否匹配）"));
            return;
        }
        sub.complete();
    }

    @Override
    public String outputEncoding() {
        return "pcm16";
    }

    @Override
    public int outputSampleRate() {
        return multimodalProfile ? 24000 : sampleRate;
    }

    @Override
    public String name() {
        return "dashscope-tts";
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
