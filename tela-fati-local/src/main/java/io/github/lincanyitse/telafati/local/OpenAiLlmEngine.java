package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.LlmDoneEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

/**
 * OpenAI 兼容接口（{@code /v1/chat/completions}）流式 LLM 客户端。 造轮子：仅用 JDK HttpClient + 自研零依赖
 * JSON（core.json.Json），不依赖 Jackson 或第三方 HTTP 库。
 *
 * <p>支持：
 *
 * <ul>
 *   <li>{@code Subscription.cancel()} 立即关闭响应流中止底层 HTTP 读取（原项目无法取消 HTTP SSE 流）。
 *   <li>流式输出 {@link LlmDeltaEvent} 增量，完成时发一次 {@link LlmDoneEvent}（携带全文与 finishReason）。
 *   <li>options 支持 {@code system}、{@code messages}、{@code temperature}、{@code model}、{@code
 *       max_tokens}。
 * </ul>
 */
public class OpenAiLlmEngine implements StreamingLlmEngine {

    /** 默认 OpenAI API 根地址。 */
    public static final String DEFAULT_BASE_URL = "https://api.openai.com";

    /** 默认模型名（未显式配置模型时使用）。 */
    public static final String DEFAULT_MODEL = "gpt-4o-mini";

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private volatile boolean running = true;

    /**
     * 创建 OpenAI 兼容流式 LLM 客户端（默认连接超时 10 秒）。
     *
     * @param baseUrl API 根地址（自动补全为 {@code /v1/chat/completions}）
     * @param apiKey API Key（null 或空表示不发送 Authorization 头）
     * @param model 默认模型名
     */
    public OpenAiLlmEngine(String baseUrl, String apiKey, String model) {
        this(
                baseUrl,
                apiKey,
                model,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
    }

    /**
     * 创建 OpenAI 兼容流式 LLM 客户端。
     *
     * @param baseUrl API 根地址（自动补全为 {@code /v1/chat/completions}）
     * @param apiKey API Key（null 或空表示不发送 Authorization 头）
     * @param model 默认模型名
     * @param httpClient 自定义 HTTP 客户端
     */
    public OpenAiLlmEngine(String baseUrl, String apiKey, String model, HttpClient httpClient) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        Objects.requireNonNull(model, "model");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = (apiKey == null || apiKey.isEmpty()) ? null : apiKey;
        this.model = model;
        this.endpoint = URI.create(normalizeEndpoint(baseUrl));
    }

    static String normalizeEndpoint(String baseUrl) {
        String b = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (b.endsWith("/chat/completions")) return b;
        if (b.endsWith("/v1")) return b + "/chat/completions";
        return b + "/v1/chat/completions";
    }

    @Override
    public Flow.Publisher<TelaFatiEvent> chatStream(String prompt, Map<String, Object> options) {
        Objects.requireNonNull(prompt, "prompt");
        final HttpRequest request;
        try {
            HttpRequest.Builder builder =
                    HttpRequest.newBuilder()
                            .uri(endpoint)
                            .header("Content-Type", "application/json")
                            .header("Accept", "text/event-stream")
                            .timeout(Duration.ofMinutes(10))
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            buildPayload(prompt, options), StandardCharsets.UTF_8));
            if (apiKey != null) builder.header("Authorization", "Bearer " + apiKey);
            request = builder.build();
        } catch (RuntimeException e) {
            throw new IllegalStateException("构建 LLM 请求失败: " + e.getMessage(), e);
        }

        return subscriber -> {
            StreamSession session = new StreamSession(subscriber, request);
            subscriber.onSubscribe(session);
            if (session.cancelled) return;
            Thread worker = new Thread(session::run, "tela-llm-stream");
            worker.setDaemon(true);
            session.worker = worker;
            worker.start();
        };
    }

    private String buildPayload(String prompt, Map<String, Object> options) {
        Map<String, Object> payload = new LinkedHashMap<>();
        Object modelOpt = options == null ? null : options.get("model");
        payload.put("model", modelOpt instanceof String s && !s.isEmpty() ? s : model);

        List<Map<String, String>> messages = new ArrayList<>();
        Object system = options == null ? null : options.get("system");
        if (system instanceof String sys && !sys.isEmpty()) {
            messages.add(Map.of("role", "system", "content", sys));
        }
        Object history = options == null ? null : options.get("messages");
        if (history instanceof List<?> historyList) {
            for (Object entry : historyList) {
                Map<String, Object> m = Json.asObject(entry);
                if (m != null) {
                    String role = Json.str(m.get("role"), "user");
                    String content = Json.str(m.get("content"), "");
                    messages.add(Map.of("role", role, "content", content));
                }
            }
        }
        messages.add(Map.of("role", "user", "content", prompt));
        payload.put("messages", messages);
        payload.put("stream", true);

        Object temperature = options == null ? null : options.get("temperature");
        if (temperature instanceof Number n) payload.put("temperature", n.doubleValue());
        Object maxTokens = options == null ? null : options.get("max_tokens");
        if (maxTokens instanceof Number n) payload.put("max_tokens", n.intValue());
        return Json.stringify(payload);
    }

    private final class StreamSession implements Flow.Subscription {
        private final Flow.Subscriber<? super TelaFatiEvent> downstream;
        private final HttpRequest request;
        private final AtomicReference<InputStream> bodyRef = new AtomicReference<>();
        private volatile Thread worker;
        private volatile boolean cancelled;
        private boolean terminated;

        StreamSession(Flow.Subscriber<? super TelaFatiEvent> downstream, HttpRequest request) {
            this.downstream = downstream;
            this.request = request;
        }

        void run() {
            StringBuilder full = new StringBuilder();
            String finishReason = "stop";
            HttpResponse<InputStream> response = null;
            try {
                if (!running) throw new IllegalStateException(name() + " 已关闭");
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
                if (response.statusCode() != 200) {
                    String errBody;
                    try (InputStream is = response.body()) {
                        byte[] raw = is.readNBytes(2048);
                        errBody = new String(raw, StandardCharsets.UTF_8);
                    }
                    fail(
                            new IllegalStateException(
                                    "LLM 服务返回 HTTP " + response.statusCode() + ": " + errBody));
                    return;
                }
                InputStream body = response.body();
                bodyRef.set(body);
                if (cancelled) {
                    body.close();
                    return;
                }

                try (BufferedReader reader =
                        new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
                    String line;
                    while (!cancelled && (line = reader.readLine()) != null) {
                        if (!line.startsWith("data:")) continue;
                        String data = line.substring(5).strip();
                        if (data.isEmpty()) continue;
                        if ("[DONE]".equals(data)) break;
                        Map<String, Object> json = Json.tryParseObject(data);
                        if (json == null) continue; // 忽略无法解析的非 JSON 扩展行

                        List<Object> choices = Json.asList(json.get("choices"));
                        if (choices == null || choices.isEmpty()) continue;
                        Map<String, Object> choice0 = Json.asObject(choices.get(0));
                        if (choice0 == null) continue;

                        Object fr = choice0.get("finish_reason");
                        if (fr instanceof String frs && !frs.isEmpty()) finishReason = frs;

                        Map<String, Object> delta = Json.asObject(choice0.get("delta"));
                        String text = delta != null ? Json.str(delta.get("content"), null) : null;
                        if (text != null && !text.isEmpty() && !cancelled) {
                            full.append(text);
                            downstream.onNext(new LlmDeltaEvent(text));
                        }
                    }
                }
                if (!cancelled && !terminated) {
                    terminated = true;
                    downstream.onNext(new LlmDoneEvent(full.toString(), finishReason));
                    downstream.onComplete();
                }
            } catch (Throwable t) {
                if (cancelled) return;
                fail(t);
            }
        }

        private void fail(Throwable t) {
            if (terminated || cancelled) return;
            terminated = true;
            closeBodyQuietly();
            downstream.onError(t);
        }

        private void closeBodyQuietly() {
            InputStream is = bodyRef.getAndSet(null);
            if (is != null) {
                try {
                    is.close();
                } catch (IOException ignored) {
                }
            }
        }

        @Override
        public void request(long n) {
            /* 推式 SSE 流：由网络缓冲自然反压 */
        }

        @Override
        public void cancel() {
            cancelled = true;
            closeBodyQuietly();
            Thread w = worker;
            if (w != null && w != Thread.currentThread()) w.interrupt();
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
