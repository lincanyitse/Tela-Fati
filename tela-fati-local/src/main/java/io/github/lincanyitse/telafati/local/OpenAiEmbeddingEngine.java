package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.rag.EmbeddingEngine;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * OpenAI 兼容向量化客户端（{@code POST /v1/embeddings}）。仅使用 JDK {@link HttpClient} 与自研 {@link Json}，零第三方依赖。
 *
 * <p>可用于 OpenAI（{@code text-embedding-3-small} 等）、阿里云百炼 compatible-mode（{@code
 * text-embedding-v3/v4}）、 火山方舟（{@code /api/v3/embeddings}，base-url 传 {@code
 * https://ark.cn-beijing.volces.com/api/v3}）、腾讯混元（{@code /v1/embeddings}）等 OpenAI 兼容 {@code
 * /embeddings} 接口。请求体固定发 {@code model}、{@code input}、{@code encoding_format="float"}，仅当 {@code
 * dimensions > 0} 时追加 {@code dimensions}（部分模型不支持该字段，按需配置）。响应仅支持 float 数组格式，其他类型（如 base64）报可读错误。
 */
public final class OpenAiEmbeddingEngine implements EmbeddingEngine {

    /** 默认 OpenAI API 根地址。 */
    public static final String DEFAULT_BASE_URL = "https://api.openai.com";

    /** 默认模型名。 */
    public static final String DEFAULT_MODEL = "text-embedding-3-small";

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final int dimensions;
    private final Map<String, Object> defaultExtraBody;
    private final Duration requestTimeout;
    private volatile boolean running = true;

    /**
     * 创建 OpenAI 兼容向量化引擎（默认维度由模型决定）。
     *
     * @param baseUrl API 根地址（自动补全为 {@code /v1/embeddings}，可传完整地址）
     * @param apiKey API Key（可空；非空时通过 Bearer 头发送）
     * @param model 模型名（如 {@code text-embedding-3-small}）
     */
    public OpenAiEmbeddingEngine(String baseUrl, String apiKey, String model) {
        this(
                baseUrl,
                apiKey,
                model,
                -1,
                Map.of(),
                StreamingHttpSupport.newHttpClient(null),
                Duration.ofSeconds(60));
    }

    /**
     * 创建 OpenAI 兼容向量化引擎（完整参数）。
     *
     * @param baseUrl API 根地址
     * @param apiKey API Key（可空）
     * @param model 模型名（null/空白用默认）
     * @param dimensions 期望向量维度（{@code <= 0} 表示不下发 {@code dimensions}，由模型默认决定）
     * @param defaultExtraBody 附加顶层请求字段（不覆盖 {@code model}/{@code input}/{@code
     *     encoding_format}/{@code dimensions}）
     * @param httpClient HTTP 客户端
     * @param requestTimeout 单次请求超时
     */
    public OpenAiEmbeddingEngine(
            String baseUrl,
            String apiKey,
            String model,
            int dimensions,
            Map<String, Object> defaultExtraBody,
            HttpClient httpClient,
            Duration requestTimeout) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = apiKey;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
        this.dimensions = dimensions > 0 ? dimensions : -1;
        this.defaultExtraBody =
                defaultExtraBody == null ? Map.of() : new LinkedHashMap<>(defaultExtraBody);
        this.requestTimeout = requestTimeout != null ? requestTimeout : Duration.ofSeconds(60);
        this.endpoint = StreamingHttpSupport.resolveEndpoint(baseUrl, "/v1", "/embeddings");
    }

    @Override
    public float[] embed(String text) {
        Objects.requireNonNull(text, "text");
        if (!running) throw new IllegalStateException(name() + " 已关闭");
        if (text.isEmpty()) return new float[0];
        List<float[]> vectors = request(List.of(text));
        return vectors.isEmpty() ? new float[0] : vectors.get(0);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        Objects.requireNonNull(texts, "texts");
        if (!running) throw new IllegalStateException(name() + " 已关闭");
        if (texts.isEmpty()) return List.of();
        List<String> inputs = EmbeddingSupport.normalizeInputs(texts);
        if (inputs == null) return EmbeddingSupport.emptyVectors(texts.size());
        return request(inputs);
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    @Override
    public String name() {
        return "openai-embedding";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        running = false;
    }

    private List<float[]> request(List<String> inputs) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("input", inputs.size() == 1 ? inputs.get(0) : inputs);
        payload.put("encoding_format", "float");
        if (dimensions > 0) payload.put("dimensions", dimensions);
        StreamingHttpSupport.mergeProtected(
                payload, defaultExtraBody, "model", "input", "encoding_format", "dimensions");
        String body = Json.stringify(payload);
        HttpRequest request =
                StreamingHttpSupport.baseRequest(endpoint, requestTimeout, apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build();
        try {
            HttpResponse<String> response =
                    httpClient.send(
                            request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String respBody = response.body();
            if (response.statusCode() != 200) {
                throw new IllegalStateException(
                        StreamingHttpSupport.describeHttpError(
                                "Embedding 服务", response.statusCode(), respBody));
            }
            return EmbeddingSupport.parseOpenAiData(respBody, inputs.size());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Embedding 请求被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("Embedding 网络请求失败: " + e.getMessage(), e);
        }
    }
}
