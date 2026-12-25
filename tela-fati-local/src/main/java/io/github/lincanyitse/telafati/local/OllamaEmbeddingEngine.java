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
 * Ollama 本地向量化客户端（原生 {@code POST /api/embed}，Ollama 0.2.x+ 提供；旧版单条 {@code /api/embeddings} 不使用）。
 * 默认模型 {@code nomic-embed-text}，可按需改为 {@code bge-m3} 等已 pull 的本地 Embedding 模型；无需 API Key。
 *
 * <p>请求体 {@code {"model":...,"input": <string 或 string[]>}}；响应 {@code
 * {"embeddings":[[...],...]}}。零第三方依赖。 若服务返回缺少 {@code embeddings} 或数量不匹配，抛可读 {@link
 * IllegalStateException}。
 */
public final class OllamaEmbeddingEngine implements EmbeddingEngine {

    /** 默认 Ollama 服务根地址。 */
    public static final String DEFAULT_BASE_URL = "http://localhost:11434";

    /** 默认 Embedding 模型。 */
    public static final String DEFAULT_MODEL = "nomic-embed-text";

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String model;
    private final Duration requestTimeout;
    private volatile boolean running = true;

    /**
     * 创建 Ollama 向量化引擎（默认超时 60s）。
     *
     * @param baseUrl Ollama 根地址（默认 {@code http://localhost:11434}，可带 {@code /v1} 或完整 {@code
     *     /api/embed}）
     * @param model 模型名（null/空白用 {@link #DEFAULT_MODEL}）
     */
    public OllamaEmbeddingEngine(String baseUrl, String model) {
        this(baseUrl, model, StreamingHttpSupport.newHttpClient(null), Duration.ofSeconds(60));
    }

    /**
     * 创建 Ollama 向量化引擎（完整参数）。
     *
     * @param baseUrl Ollama 根地址
     * @param model 模型名（null/空白用默认）
     * @param httpClient HTTP 客户端
     * @param requestTimeout 单次请求超时
     */
    public OllamaEmbeddingEngine(
            String baseUrl, String model, HttpClient httpClient, Duration requestTimeout) {
        String base = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl.strip();
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.requestTimeout = requestTimeout != null ? requestTimeout : Duration.ofSeconds(60);
        this.endpoint = StreamingHttpSupport.resolveOllamaEmbedEndpoint(base);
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
        return -1;
    }

    @Override
    public String name() {
        return "ollama-embedding";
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
        String body = Json.stringify(payload);
        HttpRequest request =
                StreamingHttpSupport.baseRequest(endpoint, requestTimeout, null)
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
                                "Ollama Embedding 服务", response.statusCode(), respBody));
            }
            return EmbeddingSupport.parseOllamaEmbeddings(respBody, inputs.size());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ollama Embedding 请求被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("Ollama Embedding 网络请求失败: " + e.getMessage(), e);
        }
    }
}
