package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;

/**
 * OpenAI 兼容语音合成客户端（{@code /v1/audio/speech}），适配 OpenAI TTS、SiliconFlow TTS、OpenRouter 及自部署
 * Kokoro-FastAPI / Speaches 等网关（纯 JDK HttpClient + 自研 {@link Json} 实现）。
 *
 * <p>输出格式由 {@code responseFormat} 决定：
 *
 * <ul>
 *   <li>{@code mp3}（默认）：输出 MP3 流（{@link #outputEncoding()} 为 {@code "mp3"}），下游经 {@link
 *       PcmTtsEngine} 用自研解码转 PCM。
 *   <li>{@code pcm}：输出 24kHz 单声道裸 PCM16（{@link #outputEncoding()} 为 {@code "pcm16"}），无解码开销、首包延迟最低。
 * </ul>
 */
public final class OpenAiTtsEngine implements StreamingTtsEngine {

    /** 默认 OpenAI API 根地址。 */
    public static final String DEFAULT_BASE_URL = "https://api.openai.com";

    /** 默认模型名。 */
    public static final String DEFAULT_MODEL = "gpt-4o-mini-tts";

    /** 默认音色。 */
    public static final String DEFAULT_VOICE = "alloy";

    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(2);

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final String voice;
    private final String responseFormat;
    private final String instructions;
    private final Double speed;
    private final Map<String, Object> defaultExtraBody;
    private final Duration requestTimeout;
    private final Set<PushSubscription<byte[]>> activeSessions = ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建 OpenAI 兼容 TTS 客户端（默认 MP3 输出）。
     *
     * @param baseUrl API 根地址
     * @param apiKey API Key（可空）
     * @param model 模型名
     * @param voice 音色名
     * @param responseFormat 响应格式：{@code "mp3"}（默认）或 {@code "pcm"}（24kHz 裸 PCM16）
     */
    public OpenAiTtsEngine(
            String baseUrl, String apiKey, String model, String voice, String responseFormat) {
        this(
                baseUrl,
                apiKey,
                model,
                voice,
                responseFormat,
                null,
                null,
                Map.of(),
                StreamingHttpSupport.newHttpClient(null),
                DEFAULT_TIMEOUT);
    }

    /**
     * 创建 OpenAI 兼容 TTS 客户端（完整参数）。
     *
     * @param baseUrl API 根地址
     * @param apiKey API Key（可空）
     * @param model 模型名（null/空白用默认）
     * @param voice 音色名（null/空白用 {@link #DEFAULT_VOICE}）
     * @param responseFormat {@code "mp3"} 或 {@code "pcm"}（null/空白默认 {@code "mp3"}）
     * @param instructions 语气/风格指令（仅非空发送，如 gpt-4o-mini-tts 支持）
     * @param speed 语速倍率（null 不发送）
     * @param defaultExtraBody 附加请求字段（不覆盖 {@code input}）
     * @param httpClient HTTP 客户端
     * @param requestTimeout 单次请求超时
     */
    public OpenAiTtsEngine(
            String baseUrl,
            String apiKey,
            String model,
            String voice,
            String responseFormat,
            String instructions,
            Double speed,
            Map<String, Object> defaultExtraBody,
            HttpClient httpClient,
            Duration requestTimeout) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = apiKey;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
        this.voice = voice == null || voice.isBlank() ? DEFAULT_VOICE : voice.strip();
        String fmt =
                responseFormat == null || responseFormat.isBlank()
                        ? "mp3"
                        : responseFormat.strip().toLowerCase(Locale.ROOT);
        if (!"mp3".equals(fmt) && !"pcm".equals(fmt)) {
            throw new IllegalArgumentException(
                    "OpenAI TTS response-format 仅支持 mp3 或 pcm，当前为: " + responseFormat);
        }
        this.responseFormat = fmt;
        this.instructions = instructions == null || instructions.isBlank() ? null : instructions;
        this.speed = speed;
        this.defaultExtraBody =
                defaultExtraBody == null ? Map.of() : new LinkedHashMap<>(defaultExtraBody);
        this.requestTimeout = requestTimeout != null ? requestTimeout : DEFAULT_TIMEOUT;
        this.endpoint = StreamingHttpSupport.resolveEndpoint(baseUrl, "/v1", "/audio/speech");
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
            sub.start("tela-openai-tts", () -> runStream(sub, request));
        };
    }

    private HttpRequest buildRequest(String text, Map<String, Object> options) {
        String effectiveVoice = StreamingHttpSupport.optionString(options, "voice", voice);
        String instructionsValue =
                StreamingHttpSupport.optionString(options, "instructions", instructions);
        Object speedOpt = StreamingHttpSupport.optionAny(options, "speed");
        Double effectiveSpeed = speedOpt instanceof Number n ? n.doubleValue() : speed;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("input", text);
        payload.put("voice", effectiveVoice);
        payload.put("response_format", responseFormat);
        if (instructionsValue != null) payload.put("instructions", instructionsValue);
        if (effectiveSpeed != null) payload.put("speed", effectiveSpeed);
        StreamingHttpSupport.mergeExtraOption(
                payload, defaultExtraBody, options, "input", "response_format");

        HttpRequest.Builder b =
                StreamingHttpSupport.baseRequest(endpoint, requestTimeout, apiKey)
                        .header("Accept", "audio/*")
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        Json.stringify(payload), StandardCharsets.UTF_8));
        return b.build();
    }

    private void runStream(PushSubscription<byte[]> sub, HttpRequest request) throws Exception {
        InputStream body =
                StreamingHttpSupport.openCheckedStream(httpClient, request, sub, "OpenAI TTS");
        if (body == null) return;
        try (body) {
            byte[] buf = new byte[8192];
            int n;
            while (!sub.isCancelled() && (n = body.read(buf)) != -1) {
                if (n == 0) continue;
                sub.emit(Arrays.copyOf(buf, n));
            }
        }
        sub.complete();
    }

    @Override
    public String outputEncoding() {
        return "pcm".equals(responseFormat) ? "pcm16" : "mp3";
    }

    @Override
    public int outputSampleRate() {
        return 24000;
    }

    @Override
    public String name() {
        return "openai-tts";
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
