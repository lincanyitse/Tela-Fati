package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.LlmDoneEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.ToolCallEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.SseEventReader.SseEvent;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;

/**
 * OpenAI 兼容接口（{@code /v1/chat/completions}）流式 LLM 客户端。 造轮子：仅用 JDK HttpClient + 自研零依赖
 * JSON（core.json.Json），不依赖 Jackson 或第三方 HTTP 库。
 *
 * <p>支持：
 *
 * <ul>
 *   <li>{@code Subscription.cancel()} 立即关闭响应流中止底层 HTTP 读取。
 *   <li>流式输出 {@link LlmDeltaEvent} 增量，完成时发一次 {@link LlmDoneEvent}（携带正文全文与 finishReason）。
 *   <li>options 支持 {@code system}、{@code messages}、{@code temperature}、{@code model}、{@code
 *       max_tokens}，以及透传厂商私有参数的 {@code extraBody}/{@code extra-body}（如 {@code
 *       enable_thinking=false} 关闭思考）。
 *   <li>工具与多模态：{@code options.tools} / {@code options.tool_choice} 透传顶层工具定义（不能被 {@code extraBody}
 *       覆盖），流式 {@code delta.tool_calls} 按 {@code index} 聚合后在完成事件前为每个工具发一次完整的 {@link ToolCallEvent}；
 *       {@code options.images}（URL / data URI / 本地图片路径 / byte[] 列表）非空时把本轮 user 消息组装为多模态 content
 *       parts； 历史 {@code messages} 中的多模态 {@code content} 数组与 {@code role=tool}、{@code tool_calls}
 *       原样透传。{@code prompt} 传 {@code null} 时不追加新 user 消息（须配合非空 {@code options.messages}），用于纯工具结果续轮。
 *   <li>默认忽略推理增量 {@code delta.reasoning_content} 以保证语音首包延迟；显式开启 {@code includeReasoning} 后作为 {@link
 *       LlmDeltaEvent} 额外发出（仅供文本展示，不建议在语音流水线开启）。
 * </ul>
 */
public class OpenAiLlmEngine implements StreamingLlmEngine {

    /** 默认 OpenAI API 根地址。 */
    public static final String DEFAULT_BASE_URL = "https://api.openai.com";

    /** 默认模型名（未显式配置模型时使用）。 */
    public static final String DEFAULT_MODEL = "gpt-4o-mini";

    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofMinutes(10);

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final Map<String, Object> defaultExtraBody;
    private final boolean includeReasoning;
    private final Duration requestTimeout;
    private final Set<PushSubscription<TelaFatiEvent>> activeSessions =
            ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建 OpenAI 兼容流式 LLM 客户端（默认连接超时 10 秒）。
     *
     * @param baseUrl API 根地址（自动补全为 {@code /v1/chat/completions}）
     * @param apiKey API Key（null 或空表示不发送 Authorization 头）
     * @param model 默认模型名
     */
    public OpenAiLlmEngine(String baseUrl, String apiKey, String model) {
        this(baseUrl, apiKey, model, StreamingHttpSupport.newHttpClient(null));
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
        this(baseUrl, apiKey, model, httpClient, Map.of(), false);
    }

    /**
     * 创建支持默认 {@code extraBody} 透传与推理增量开关的 OpenAI 兼容流式 LLM 客户端。
     *
     * @param baseUrl API 根地址（支持根域名、以 {@code /v1}（或 {@code /v4}、{@code /v3}）等版本段结尾的地址、或完整 {@code
     *     /chat/completions} 地址）
     * @param apiKey API Key（null 或空表示不发送 Authorization 头）
     * @param model 默认模型名
     * @param httpClient 自定义 HTTP 客户端
     * @param defaultExtraBody 默认附加请求字段（与单次 options 中的 {@code extraBody} 合并，不能覆盖 {@code messages} 与
     *     {@code stream}）；可为 null
     * @param includeReasoning 是否把推理模型的 {@code delta.reasoning_content} 也作为增量事件发出（默认建议 false）
     */
    public OpenAiLlmEngine(
            String baseUrl,
            String apiKey,
            String model,
            HttpClient httpClient,
            Map<String, Object> defaultExtraBody,
            boolean includeReasoning) {
        this(
                baseUrl,
                apiKey,
                model,
                httpClient,
                defaultExtraBody,
                includeReasoning,
                DEFAULT_REQUEST_TIMEOUT);
    }

    /**
     * 创建支持自定义请求超时的 OpenAI 兼容流式 LLM 客户端（供工厂按 {@code timeout-seconds} 配置调用）。
     *
     * @param baseUrl API 根地址
     * @param apiKey API Key（可空）
     * @param model 默认模型名
     * @param httpClient HTTP 客户端
     * @param defaultExtraBody 默认附加请求字段
     * @param includeReasoning 是否输出推理内容增量
     * @param requestTimeout 单次请求超时（null 时用 10 分钟）
     */
    public OpenAiLlmEngine(
            String baseUrl,
            String apiKey,
            String model,
            HttpClient httpClient,
            Map<String, Object> defaultExtraBody,
            boolean includeReasoning,
            Duration requestTimeout) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        Objects.requireNonNull(model, "model");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = (apiKey == null || apiKey.isEmpty()) ? null : apiKey;
        this.model = model;
        this.defaultExtraBody =
                defaultExtraBody == null ? Map.of() : new LinkedHashMap<>(defaultExtraBody);
        this.includeReasoning = includeReasoning;
        this.requestTimeout = requestTimeout != null ? requestTimeout : DEFAULT_REQUEST_TIMEOUT;
        this.endpoint = StreamingHttpSupport.resolveEndpoint(baseUrl, "/v1", "/chat/completions");
    }

    @Override
    public Flow.Publisher<TelaFatiEvent> chatStream(String prompt, Map<String, Object> options) {
        HttpRequest.Builder builder =
                StreamingHttpSupport.baseRequest(endpoint, requestTimeout, apiKey)
                        .header("Accept", "text/event-stream")
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        buildPayload(prompt, options), StandardCharsets.UTF_8));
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
            boolean emitReasoning = resolveIncludeReasoning(options);
            sub.start("tela-llm-stream", () -> runStream(sub, request, emitReasoning));
        };
    }

    private boolean resolveIncludeReasoning(Map<String, Object> options) {
        Object opt =
                StreamingHttpSupport.optionAny(options, "includeReasoning", "include_reasoning");
        return opt instanceof Boolean b ? b : includeReasoning;
    }

    private String buildPayload(String prompt, Map<String, Object> options) {
        if (prompt == null
                && (options == null
                        || !(options.get("messages") instanceof List<?> ml && !ml.isEmpty()))) {
            throw new IllegalArgumentException("prompt 为 null 时必须提供非空 options.messages");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        Object modelOpt = options == null ? null : options.get("model");
        payload.put("model", modelOpt instanceof String s && !s.isEmpty() ? s : model);

        List<Map<String, Object>> messages = new ArrayList<>();
        Object system = options == null ? null : options.get("system");
        if (system instanceof String sys && !sys.isEmpty()) {
            Map<String, Object> sysMsg = new LinkedHashMap<>();
            sysMsg.put("role", "system");
            sysMsg.put("content", sys);
            messages.add(sysMsg);
        }
        Object history = options == null ? null : options.get("messages");
        if (history instanceof List<?> historyList) {
            for (Object entry : historyList) {
                Map<String, Object> m = Json.asObject(entry);
                if (m == null) continue;
                Map<String, Object> copy = new LinkedHashMap<>();
                String role = Json.str(m.get("role"), "user");
                copy.put("role", role);
                Object content = m.get("content");
                if (content instanceof List<?> parts) {
                    copy.put("content", parts);
                } else if (content == null && m.get("tool_calls") != null) {
                    copy.put("content", null);
                } else {
                    copy.put("content", Json.str(content, ""));
                }
                if (m.get("tool_calls") != null) copy.put("tool_calls", m.get("tool_calls"));
                if (m.get("tool_call_id") != null) copy.put("tool_call_id", m.get("tool_call_id"));
                if (m.get("name") instanceof String nameVal) copy.put("name", nameVal);
                messages.add(copy);
            }
        }
        if (prompt != null) {
            Map<String, Object> userMsg = new LinkedHashMap<>();
            userMsg.put("role", "user");
            Object images = options == null ? null : options.get("images");
            if (images instanceof List<?> imgs && !imgs.isEmpty()) {
                String defaultMime =
                        options != null
                                        && options.get("imageMime") instanceof String im
                                        && !im.isEmpty()
                                ? im
                                : "image/jpeg";
                List<Map<String, Object>> parts = new ArrayList<>();
                Map<String, Object> textPart = new LinkedHashMap<>();
                textPart.put("type", "text");
                textPart.put("text", prompt);
                parts.add(textPart);
                for (Object img : imgs) {
                    Map<String, Object> urlObj = new LinkedHashMap<>();
                    urlObj.put("url", resolveImageUrl(img, defaultMime));
                    Map<String, Object> imgPart = new LinkedHashMap<>();
                    imgPart.put("type", "image_url");
                    imgPart.put("image_url", urlObj);
                    parts.add(imgPart);
                }
                userMsg.put("content", parts);
            } else {
                userMsg.put("content", prompt);
            }
            messages.add(userMsg);
        }
        payload.put("messages", messages);
        payload.put("stream", true);

        Object temperature = options == null ? null : options.get("temperature");
        if (temperature instanceof Number n) payload.put("temperature", n.doubleValue());
        Object maxTokens = options == null ? null : options.get("max_tokens");
        if (maxTokens instanceof Number n) payload.put("max_tokens", n.intValue());

        StreamingHttpSupport.mergeExtraOption(
                payload, defaultExtraBody, options, "messages", "stream", "tools", "tool_choice");
        Object tools = options == null ? null : options.get("tools");
        if (tools instanceof List<?> tl && !tl.isEmpty()) payload.put("tools", tl);
        Object toolChoice = options == null ? null : options.get("tool_choice");
        if (toolChoice != null) payload.put("tool_choice", toolChoice);
        return Json.stringify(payload);
    }

    private static String resolveImageUrl(Object image, String defaultMime) {
        if (image instanceof byte[] bytes) {
            return "data:" + defaultMime + ";base64," + Base64.getEncoder().encodeToString(bytes);
        }
        if (image instanceof String raw && !raw.isBlank()) {
            String s = raw.strip();
            if (s.startsWith("data:") || s.startsWith("http://") || s.startsWith("https://")) {
                return s;
            }
            Path path = Path.of(s);
            if (!Files.isRegularFile(path)) {
                throw new IllegalArgumentException("images 中的本地图片文件不存在: " + s);
            }
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(path);
            } catch (IOException e) {
                throw new IllegalArgumentException("读取本地图片文件失败: " + s, e);
            }
            String lower = s.toLowerCase(Locale.ROOT);
            String mime =
                    lower.endsWith(".png")
                            ? "image/png"
                            : lower.endsWith(".gif")
                                    ? "image/gif"
                                    : lower.endsWith(".webp") ? "image/webp" : "image/jpeg";
            return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
        }
        throw new IllegalArgumentException("不支持的 images 元素类型（支持 String URL/data URI/路径或 byte[]）");
    }

    private void runStream(
            PushSubscription<TelaFatiEvent> sub, HttpRequest request, boolean emitReasoning)
            throws Exception {
        StringBuilder full = new StringBuilder();
        String finishReason = "stop";
        Map<Integer, ToolAcc> toolAccs = new TreeMap<>();
        InputStream body =
                StreamingHttpSupport.openCheckedStream(httpClient, request, sub, "LLM 服务");
        if (body == null) return;

        try (body) {
            SseEventReader reader = new SseEventReader(body);
            SseEvent event;
            while (!sub.isCancelled() && (event = reader.next()) != null) {
                String data = event.data().strip();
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
                if (delta == null) continue;
                if (emitReasoning) {
                    String reasoning = Json.str(delta.get("reasoning_content"), null);
                    if (reasoning != null && !reasoning.isEmpty())
                        sub.emit(new LlmDeltaEvent(reasoning));
                }
                String text = Json.str(delta.get("content"), null);
                if (text != null && !text.isEmpty()) {
                    full.append(text);
                    sub.emit(new LlmDeltaEvent(text));
                }
                List<Object> toolDeltas = Json.asList(delta.get("tool_calls"));
                if (toolDeltas != null) {
                    for (Object item : toolDeltas) {
                        Map<String, Object> td = Json.asObject(item);
                        if (td == null) continue;
                        int idx = Json.intVal(td.get("index"), 0);
                        ToolAcc acc = toolAccs.computeIfAbsent(idx, ToolAcc::new);
                        String tid = Json.str(td.get("id"), null);
                        if (tid != null && !tid.isEmpty()) acc.id = tid;
                        Map<String, Object> fn = Json.asObject(td.get("function"));
                        if (fn != null) {
                            String fnName = Json.str(fn.get("name"), null);
                            if (fnName != null && !fnName.isEmpty()) acc.name = fnName;
                            String argPart = Json.str(fn.get("arguments"), null);
                            if (argPart != null) acc.arguments.append(argPart);
                        }
                    }
                }
            }
        }
        if (!sub.isCancelled()) {
            for (ToolAcc acc : toolAccs.values()) {
                sub.emit(new ToolCallEvent(acc.id, acc.name, acc.arguments.toString(), acc.index));
            }
        }
        sub.emit(new LlmDoneEvent(full.toString(), finishReason));
        sub.complete();
    }

    private static final class ToolAcc {
        final int index;
        String id = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();

        ToolAcc(int index) {
            this.index = index;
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
        StreamingHttpSupport.cancelAll(activeSessions);
    }
}
