package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.LlmDoneEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.SseEventReader.SseEvent;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;

/**
 * Anthropic Claude 原生 Messages API（{@code /v1/messages}）流式 LLM 客户端（纯 JDK HttpClient + 自研 {@link
 * Json} 实现，零第三方 SDK/HTTP/JSON 依赖）。
 *
 * <p>协议要点：
 *
 * <ul>
 *   <li>鉴权头 {@code x-api-key} 与 {@code anthropic-version: 2023-06-01}；
 *   <li>{@code system} 放在请求体顶层，{@code messages} 仅包含 {@code user}/{@code assistant} 角色（历史中的 {@code
 *       system} 消息自动提取合并到顶层 {@code system}）；{@code max_tokens} 必填；
 *   <li>SSE 只把 {@code content_block_delta} 中 {@code delta.type == "text_delta"} 的文本发给下游（语音场景默认忽略
 *       {@code thinking_delta}），在 {@code message_stop}（或流正常 EOF）时发一次 {@link LlmDoneEvent} 后结束；
 *       {@code event: error} 或 HTTP 非 200 触发一次 {@code onError}。
 * </ul>
 */
public final class AnthropicLlmEngine implements StreamingLlmEngine {

    /** 默认 Anthropic API 根地址。 */
    public static final String DEFAULT_BASE_URL = "https://api.anthropic.com";

    /** 默认模型 ID（低延迟高性价比 Haiku，可用 {@code model} 配置改为 Sonnet/Opus 系列）。 */
    public static final String DEFAULT_MODEL = "claude-haiku-5-5";

    /** 默认 Anthropic API 版本头。 */
    public static final String ANTHROPIC_VERSION = "2023-06-01";

    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofMinutes(10);

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final int defaultMaxTokens;
    private final Map<String, Object> defaultExtraBody;
    private final Duration requestTimeout;
    private final Set<PushSubscription<TelaFatiEvent>> activeSessions =
            ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建 Claude 原生流式 LLM 客户端。
     *
     * @param baseUrl API 根地址（如 {@code https://api.anthropic.com} 或以 {@code /v1} 结尾的前缀）
     * @param apiKey Anthropic API Key（通过 {@code x-api-key} 头发送）
     * @param model 默认模型 ID（null 或空白时使用 {@link #DEFAULT_MODEL}）
     */
    public AnthropicLlmEngine(String baseUrl, String apiKey, String model) {
        this(baseUrl, apiKey, model, StreamingHttpSupport.newHttpClient(null));
    }

    /**
     * 创建 Claude 原生流式 LLM 客户端（自定义 HttpClient）。
     *
     * @param baseUrl API 根地址
     * @param apiKey Anthropic API Key
     * @param model 默认模型 ID
     * @param httpClient HTTP 客户端
     */
    public AnthropicLlmEngine(String baseUrl, String apiKey, String model, HttpClient httpClient) {
        this(baseUrl, apiKey, model, httpClient, 1024, Map.of(), DEFAULT_REQUEST_TIMEOUT);
    }

    /**
     * 创建 Claude 原生流式 LLM 客户端（完整参数，供工厂使用）。
     *
     * @param baseUrl API 根地址
     * @param apiKey Anthropic API Key
     * @param model 默认模型 ID
     * @param httpClient HTTP 客户端
     * @param defaultMaxTokens 默认最大输出 token 数（必须为正）
     * @param defaultExtraBody 默认附加请求字段（不覆盖 {@code messages}/{@code stream}/{@code model}），如 {@code
     *     thinking}/{@code output_config}
     * @param requestTimeout 单次请求超时
     */
    public AnthropicLlmEngine(
            String baseUrl,
            String apiKey,
            String model,
            HttpClient httpClient,
            int defaultMaxTokens,
            Map<String, Object> defaultExtraBody,
            Duration requestTimeout) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = apiKey;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
        this.defaultMaxTokens = defaultMaxTokens > 0 ? defaultMaxTokens : 1024;
        this.defaultExtraBody =
                defaultExtraBody == null ? Map.of() : new LinkedHashMap<>(defaultExtraBody);
        this.requestTimeout = requestTimeout != null ? requestTimeout : DEFAULT_REQUEST_TIMEOUT;
        this.endpoint = StreamingHttpSupport.resolveEndpoint(baseUrl, "/v1", "/messages");
    }

    @Override
    public Flow.Publisher<TelaFatiEvent> chatStream(String prompt, Map<String, Object> options) {
        HttpRequest.Builder builder =
                HttpRequest.newBuilder()
                        .uri(endpoint)
                        .timeout(requestTimeout)
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .header("anthropic-version", ANTHROPIC_VERSION)
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        buildPayload(prompt, options), StandardCharsets.UTF_8));
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("x-api-key", apiKey.strip());
        }
        HttpRequest request = builder.build();

        return subscriber -> {
            PushSubscription<TelaFatiEvent> sub =
                    new PushSubscription<>(subscriber, activeSessions);
            subscriber.onSubscribe(sub);
            if (sub.isCancelled()) return;
            if (!running) {
                sub.fail(new IllegalStateException(name() + " 已关闭"));
                return;
            }
            sub.start("tela-anthropic-llm", () -> runStream(sub, request));
        };
    }

    private String buildPayload(String prompt, Map<String, Object> options) {
        Map<String, Object> payload = new LinkedHashMap<>();
        Object modelOpt = options == null ? null : options.get("model");
        payload.put("model", modelOpt instanceof String s && !s.isBlank() ? s.strip() : model);

        int maxTokens = defaultMaxTokens;
        Object mt = options == null ? null : options.get("max_tokens");
        if (mt instanceof Number n && n.intValue() > 0) maxTokens = n.intValue();
        payload.put("max_tokens", maxTokens);

        List<String> systemParts = new ArrayList<>();
        Object system = options == null ? null : options.get("system");
        if (system instanceof String sys && !sys.isBlank()) systemParts.add(sys);

        List<Map<String, String>> messages = new ArrayList<>();
        Object history = options == null ? null : options.get("messages");
        if (history instanceof List<?> historyList) {
            for (Object entry : historyList) {
                Map<String, Object> m = Json.asObject(entry);
                if (m == null) continue;
                String role = Json.str(m.get("role"), "user");
                String content = Json.str(m.get("content"), "");
                if (content.isEmpty()) continue;
                if ("system".equalsIgnoreCase(role)) {
                    systemParts.add(content);
                } else {
                    messages.add(Map.of("role", normalizeRole(role), "content", content));
                }
            }
        }
        // prompt=null 且 messages 非空：纯上下文续轮（Realtime 手动/工具模式），不再追加空 user 消息
        if (prompt != null) {
            messages.add(Map.of("role", "user", "content", prompt));
        }
        if (messages.isEmpty()) {
            throw new IllegalArgumentException(
                    "请求 messages 为空：prompt 为 null 时 options.messages 须含非空 user/assistant 消息");
        }
        if (!systemParts.isEmpty()) payload.put("system", String.join("\n", systemParts));
        payload.put("messages", messages);
        payload.put("stream", true);

        Object temperature = options == null ? null : options.get("temperature");
        if (temperature instanceof Number n) payload.put("temperature", n.doubleValue());

        StreamingHttpSupport.mergeExtraOption(
                payload, defaultExtraBody, options, "messages", "stream", "model", "system");
        return Json.stringify(payload);
    }

    private static String normalizeRole(String role) {
        return "assistant".equalsIgnoreCase(role) ? "assistant" : "user";
    }

    private void runStream(PushSubscription<TelaFatiEvent> sub, HttpRequest request)
            throws Exception {
        StringBuilder full = new StringBuilder();
        String stopReason = "end_turn";
        InputStream body =
                StreamingHttpSupport.openCheckedStream(
                        httpClient, request, sub, "Anthropic Messages");
        if (body == null) return;

        try (body) {
            SseEventReader reader = new SseEventReader(body);
            SseEvent event;
            while (!sub.isCancelled() && (event = reader.next()) != null) {
                String data = event.data().strip();
                if (data.isEmpty()) continue;
                Map<String, Object> json = Json.tryParseObject(data);
                if (json == null) continue;
                String type = Json.str(json.get("type"), event.event());
                switch (type) {
                    case "content_block_delta" -> {
                        Map<String, Object> delta = Json.asObject(json.get("delta"));
                        String deltaType = delta != null ? Json.str(delta.get("type"), "") : "";
                        if ("text_delta".equals(deltaType)) {
                            String text = Json.str(delta.get("text"), null);
                            if (text != null && !text.isEmpty()) {
                                full.append(text);
                                sub.emit(new LlmDeltaEvent(text));
                            }
                        }
                    }
                    case "message_delta" -> {
                        Map<String, Object> delta = Json.asObject(json.get("delta"));
                        String sr = delta != null ? Json.str(delta.get("stop_reason"), null) : null;
                        if (sr != null && !sr.isEmpty()) stopReason = sr;
                    }
                    case "message_stop" -> {
                        sub.emit(new LlmDoneEvent(full.toString(), stopReason));
                        sub.complete();
                        return;
                    }
                    case "error" -> {
                        sub.fail(
                                new IllegalStateException(
                                        StreamingHttpSupport.describeStreamError(
                                                "Anthropic 流式", json, data)));
                        return;
                    }
                    default -> {
                        // message_start / content_block_start / content_block_stop / ping
                        // 等无需下发给对话流水线
                    }
                }
            }
        }
        sub.emit(new LlmDoneEvent(full.toString(), stopReason));
        sub.complete();
    }

    @Override
    public String name() {
        return "anthropic-llm";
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
