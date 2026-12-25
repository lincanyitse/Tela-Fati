package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.audio.WavFile;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.StringResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * OpenAI 兼容语音识别客户端（{@code /v1/audio/transcriptions}，multipart/form-data 上传 WAV）。 适配 OpenAI
 * Whisper、gpt-4o-transcribe、Groq（whisper-large-v3-turbo）、SiliconFlow（SenseVoiceSmall）及自部署
 * faster-whisper-server 等。仅使用 JDK HttpClient 与自研 {@link WavFile}、{@link Json}，零第三方依赖。
 */
public final class OpenAiAsrEngine implements AsrEngine {

    /** 默认 OpenAI API 根地址。 */
    public static final String DEFAULT_BASE_URL = "https://api.openai.com";

    /** 默认模型名。 */
    public static final String DEFAULT_MODEL = "whisper-1";

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final String language;
    private final String prompt;
    private final Duration requestTimeout;
    private volatile boolean running = true;

    /**
     * 创建 OpenAI 兼容 ASR 引擎。
     *
     * @param baseUrl API 根地址（自动补全为 {@code /v1/audio/transcriptions}，可传完整地址）
     * @param apiKey API Key（可空；非空时通过 Bearer 头发送）
     * @param model 模型名（如 {@code whisper-1}、{@code whisper-large-v3-turbo}）
     */
    public OpenAiAsrEngine(String baseUrl, String apiKey, String model) {
        this(
                baseUrl,
                apiKey,
                model,
                null,
                null,
                StreamingHttpSupport.newHttpClient(null),
                Duration.ofMinutes(2));
    }

    /**
     * 创建 OpenAI 兼容 ASR 引擎（完整参数）。
     *
     * @param baseUrl API 根地址
     * @param apiKey API Key（可空）
     * @param model 模型名
     * @param language 语言提示（ISO-639-1，如 {@code "zh"}，可空）
     * @param prompt 提示词（可空）
     * @param httpClient HTTP 客户端
     * @param requestTimeout 单次请求超时
     */
    public OpenAiAsrEngine(
            String baseUrl,
            String apiKey,
            String model,
            String language,
            String prompt,
            HttpClient httpClient,
            Duration requestTimeout) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        this.model = (model == null || model.isBlank()) ? DEFAULT_MODEL : model.strip();
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = apiKey;
        this.language = StreamingHttpSupport.blankToNull(language);
        this.prompt = StreamingHttpSupport.blankToNull(prompt);
        this.requestTimeout = requestTimeout != null ? requestTimeout : Duration.ofMinutes(2);
        this.endpoint =
                StreamingHttpSupport.resolveEndpoint(baseUrl, "/v1", "/audio/transcriptions");
    }

    @Override
    public String transcribe(SpeechSegment segment) {
        Objects.requireNonNull(segment, "segment");
        if (!running) throw new IllegalStateException(name() + " 已关闭");
        byte[] pcm = segment.pcm();
        if (pcm.length == 0) return "";
        if ((pcm.length & 1) != 0) throw new IllegalArgumentException("PCM16 字节数必须为偶数");

        HttpRequest request = buildRequest(segment, requestTimeout);
        try {
            HttpResponse<String> response =
                    httpClient.send(
                            request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String respBody = response.body();
            if (response.statusCode() != 200) {
                throw new IllegalStateException(
                        StreamingHttpSupport.describeHttpError(
                                "ASR 服务", response.statusCode(), respBody));
            }
            Map<String, Object> json = Json.tryParseObject(respBody);
            String text = json != null ? Json.str(json.get("text"), null) : null;
            if (text == null) {
                throw new IllegalStateException("ASR 服务响应缺少 text 字段: " + abbreviate(respBody));
            }
            return text.strip();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ASR 请求被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("ASR 网络请求失败: " + e.getMessage(), e);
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
        byte[] pcm = segment.pcm();
        if (pcm.length == 0) return "";
        if ((pcm.length & 1) != 0) throw new IllegalArgumentException("PCM16 字节数必须为偶数");
        Objects.requireNonNull(timeout, "timeout");

        StringResponse response =
                StreamingHttpSupport.sendCancellableString(
                        httpClient, buildRequest(segment, timeout), timeout, cancelled, "ASR");
        String respBody = response.body();
        if (response.statusCode() != 200) {
            throw new IllegalStateException(
                    StreamingHttpSupport.describeHttpError(
                            "ASR 服务", response.statusCode(), respBody));
        }
        Map<String, Object> json = Json.tryParseObject(respBody);
        String text = json != null ? Json.str(json.get("text"), null) : null;
        if (text == null) {
            throw new IllegalStateException("ASR 服务响应缺少 text 字段: " + abbreviate(respBody));
        }
        return text.strip();
    }

    private HttpRequest buildRequest(SpeechSegment segment, Duration timeout) {
        byte[] pcm = segment.pcm();
        byte[] wav = WavFile.toBytes(pcm, segment.sampleRate(), 1);
        String boundary = "----telaasr" + UUID.randomUUID().toString().replace("-", "");
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("model", model);
        fields.put("response_format", "json");
        if (language != null) fields.put("language", language);
        if (prompt != null) fields.put("prompt", prompt);

        final byte[] bodyBytes;
        try {
            bodyBytes =
                    StreamingHttpSupport.buildMultipart(
                            boundary, fields, "file", "audio.wav", "audio/wav", wav);
        } catch (Exception e) {
            throw new IllegalStateException("组装 ASR multipart 请求失败: " + e.getMessage(), e);
        }

        HttpRequest.Builder builder =
                HttpRequest.newBuilder()
                        .uri(endpoint)
                        .timeout(timeout)
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
        StreamingHttpSupport.applyBearer(builder, apiKey);
        return builder.build();
    }

    private static String abbreviate(String s) {
        if (s == null) return "";
        return s.length() > 256 ? s.substring(0, 256) + "..." : s;
    }

    @Override
    public String name() {
        return "openai-asr";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        running = false;
    }
}
