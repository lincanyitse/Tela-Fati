package io.github.lincanyitse.telafati.local;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * OpenAI 兼容接口（{@code /v1/chat/completions}）的流式 LLM 客户端。
 * 适用 OpenAI、DeepSeek、通义、Kimi 及一切 OpenAI 兼容端点；
 * JDK HttpClient + SSE 解析，无额外 HTTP 客户端依赖。
 *
 * <p>options 支持的键：{@code system}（String）、{@code temperature}（Number）、
 * {@code messages}（List&lt;Map&lt;String,String&gt;&gt;，多轮历史，置于当前 prompt 之前）。</p>
 */
public class OpenAiLlmEngine implements StreamingLlmEngine {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String COMPLETIONS_PATH = "/v1/chat/completions";
    private static final String DONE_MARKER = "[DONE]";

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private volatile boolean running = true;

    /**
     * @param baseUrl OpenAI 兼容服务地址（自动追加 /v1/chat/completions），
     *                如 {@code https://api.openai.com}、{@code https://api.deepseek.com}
     * @param apiKey  API Key，可为 null/空（本地服务如 Ollama 不需要）
     * @param model   模型名
     */
    public OpenAiLlmEngine(String baseUrl, String apiKey, String model) {
        this(baseUrl, apiKey, model, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build());
    }

    public OpenAiLlmEngine(String baseUrl, String apiKey, String model, HttpClient httpClient) {
        Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        this.model = Objects.requireNonNull(model, "model must not be null");
        this.apiKey = apiKey == null || apiKey.isEmpty() ? null : apiKey;
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        String normalized = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.endpoint = URI.create(normalized + COMPLETIONS_PATH);
    }

    @Override
    public Flow.Publisher<TelaFatiEvent> chatStream(String prompt, Map<String, Object> options) {
        Objects.requireNonNull(prompt, "prompt must not be null");
        final HttpRequest request;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(endpoint)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMinutes(10))
                    .POST(HttpRequest.BodyPublishers.ofString(buildPayload(prompt, options)));
            if (apiKey != null) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
            request = builder.build();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法序列化请求体", e);
        }
        return subscriber -> httpClient
                .sendAsync(request, HttpResponse.BodyHandlers.ofLines())
                .whenComplete((response, error) -> deliver(subscriber, response, error));
    }

    @SuppressWarnings("unchecked")
    private String buildPayload(String prompt, Map<String, Object> options) throws JsonProcessingException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        List<Map<String, String>> messages = new ArrayList<>();
        Object system = options == null ? null : options.get("system");
        if (system instanceof String systemPrompt && !systemPrompt.isEmpty()) {
            messages.add(Map.of("role", "system", "content", systemPrompt));
        }
        Object history = options == null ? null : options.get("messages");
        if (history instanceof List<?> historyList) {
            for (Object entry : historyList) {
                if (entry instanceof Map<?, ?> message) {
                    messages.add((Map<String, String>) message);
                }
            }
        }
        messages.add(Map.of("role", "user", "content", prompt));
        payload.put("messages", messages);
        payload.put("stream", true);
        Object temperature = options == null ? null : options.get("temperature");
        if (temperature instanceof Number number) {
            payload.put("temperature", number.doubleValue());
        }
        return MAPPER.writeValueAsString(payload);
    }

    private void deliver(Flow.Subscriber<? super TelaFatiEvent> subscriber,
                         HttpResponse<Stream<String>> response, Throwable error) {
        if (error != null) {
            subscriber.onError(error);
            return;
        }
        if (response.statusCode() != 200) {
            String body = response.body().limit(8).collect(Collectors.joining("\n"));
            subscriber.onError(new IllegalStateException(
                    "LLM 服务返回 HTTP " + response.statusCode() + ": " + body));
            return;
        }
        try (Stream<String> lines = response.body()) {
            lines.filter(line -> line.startsWith("data:"))
                    .map(line -> line.substring("data:".length()).trim())
                    .filter(json -> !json.isEmpty() && !json.equals(DONE_MARKER))
                    .forEach(json -> emitDelta(subscriber, json));
            subscriber.onComplete();
        } catch (Throwable t) {
            subscriber.onError(t);
        }
    }

    private void emitDelta(Flow.Subscriber<? super TelaFatiEvent> subscriber, String json) {
        try {
            JsonNode root = MAPPER.readTree(json);
            String delta = root.path("choices").path(0).path("delta").path("content").asText(null);
            if (delta != null && !delta.isEmpty()) {
                subscriber.onNext(new LlmDeltaEvent(delta));
            }
        } catch (JsonProcessingException e) {
            // 跳过无法解析的 SSE 行（如服务端扩展字段）
        }
    }

    @Override
    public String name() {
        return "openai-llm";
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
