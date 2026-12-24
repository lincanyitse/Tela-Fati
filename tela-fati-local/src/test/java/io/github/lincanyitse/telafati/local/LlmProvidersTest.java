package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.LlmDoneEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LlmProvidersTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> capturedBody = new AtomicReference<>();
    private final AtomicReference<String> capturedPath = new AtomicReference<>();
    private volatile String capturedKeyHeader;
    private volatile String capturedVersionHeader;
    private volatile String responseMode = "ok";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        capturedPath.set(ex.getRequestURI().getPath());
        capturedBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        capturedKeyHeader = ex.getRequestHeaders().getFirst("x-api-key");
        capturedVersionHeader = ex.getRequestHeaders().getFirst("anthropic-version");

        if ("401".equals(responseMode)) {
            byte[] err =
                    "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\",\"message\":\"invalid x-api-key\"}}"
                            .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(401, err.length);
            ex.getResponseBody().write(err);
            ex.close();
            return;
        }

        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        if (ex.getRequestURI().getPath().endsWith("/messages")) {
            writeRaw(out, "event: message_start\ndata: {\"type\":\"message_start\"}\n\n");
            writeRaw(
                    out,
                    "event: content_block_start\ndata: {\"type\":\"content_block_start\"}\n\n");
            writeRaw(
                    out,
                    "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"secret thought\"}}\n\n");
            writeRaw(
                    out,
                    sseData("content_block_delta", Map.of("type", "text_delta", "text", "你好")));
            writeRaw(
                    out,
                    sseData("content_block_delta", Map.of("type", "text_delta", "text", "世界")));
            writeRaw(out, "event: content_block_stop\ndata: {\"type\":\"content_block_stop\"}\n\n");
            if ("sse-error".equals(responseMode)) {
                writeRaw(
                        out,
                        "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n");
            } else {
                writeRaw(
                        out,
                        "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}\n\n");
                writeRaw(out, "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n");
            }
        } else {
            writeRaw(
                    out,
                    "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"思考中\",\"content\":\"\"}}]}\n\n");
            writeRaw(out, "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n");
            writeRaw(out, "data: {\"choices\":[{\"delta\":{\"content\":\"呀\"}}]}\n\n");
            writeRaw(out, "data: [DONE]\n\n");
        }
        out.flush();
        ex.close();
    }

    private static String sseData(String event, Map<String, Object> delta) {
        return "event: "
                + event
                + "\ndata: "
                + Json.stringify(Map.of("type", event, "delta", delta))
                + "\n\n";
    }

    private static void writeRaw(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Test
    void openAiExtraBodyMergesAndReasoningOptIn() {
        Map<String, Object> defaultExtra = Map.of("enable_thinking", false, "custom_flag", "a");
        try (OpenAiLlmEngine llm =
                new OpenAiLlmEngine(
                        baseUrl,
                        "sk-test",
                        "qwen-flash",
                        HttpClient.newHttpClient(),
                        defaultExtra,
                        false)) {
            String text = llm.chat("你好", Map.of("extraBody", Map.of("custom_flag", "b")));
            assertEquals("你好呀", text);
            assertEquals("/v1/chat/completions", capturedPath.get());
            Map<String, Object> req = Json.parseObject(capturedBody.get());
            assertEquals(Boolean.FALSE, req.get("enable_thinking"));
            assertEquals("b", req.get("custom_flag"), "单次 options.extraBody 应覆盖构造默认同名键");
            assertEquals(Boolean.TRUE, req.get("stream"));
            List<Object> msgs = Json.asList(req.get("messages"));
            assertEquals(1, msgs.size(), "extraBody 不得覆盖 messages");
        }

        try (OpenAiLlmEngine llm =
                new OpenAiLlmEngine(
                        baseUrl, null, "m", HttpClient.newHttpClient(), Map.of(), true)) {
            List<TelaFatiEvent> events =
                    FlowCollectors.collectList(
                            llm.chatStream("hi", Map.of()), Duration.ofSeconds(5));
            String all =
                    events.stream()
                            .filter(LlmDeltaEvent.class::isInstance)
                            .map(e -> ((TextEvent) e).text())
                            .reduce("", String::concat);
            assertEquals("思考中你好呀", all, "includeReasoning=true 时发出 reasoning_content");
            long doneCount = events.stream().filter(LlmDoneEvent.class::isInstance).count();
            assertEquals(1, doneCount);
            LlmDoneEvent done =
                    events.stream()
                            .filter(LlmDoneEvent.class::isInstance)
                            .map(LlmDoneEvent.class::cast)
                            .findFirst()
                            .orElseThrow();
            assertEquals("你好呀", done.fullText(), "LlmDoneEvent.fullText 只含正文，不含 reasoning");
        }
    }

    @Test
    void endpointResolutionHandlesVersionRootsAndCustomPaths() {
        assertEquals(
                URI.create("https://api.openai.com/v1/chat/completions"),
                StreamingHttpSupport.resolveEndpoint(
                        "https://api.openai.com", "/v1", "/chat/completions"));
        assertEquals(
                URI.create("https://open.bigmodel.cn/api/paas/v4/chat/completions"),
                StreamingHttpSupport.resolveEndpoint(
                        "https://open.bigmodel.cn/api/paas/v4/", "/v1", "/chat/completions"));
        assertEquals(
                URI.create("https://ark.cn-beijing.volces.com/api/v3/chat/completions"),
                StreamingHttpSupport.resolveEndpoint(
                        "https://ark.cn-beijing.volces.com/api/v3", "/v1", "/chat/completions"));
        assertEquals(
                URI.create(
                        "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"),
                StreamingHttpSupport.resolveEndpoint(
                        "https://generativelanguage.googleapis.com/v1beta/openai",
                        "/v1",
                        "/chat/completions"));
        assertEquals(
                URI.create("https://api.anthropic.com/v1/messages"),
                StreamingHttpSupport.resolveEndpoint(
                        "https://api.anthropic.com/", "/v1", "/messages"));
        assertEquals(
                URI.create("https://api.anthropic.com/v1/messages"),
                StreamingHttpSupport.resolveEndpoint(
                        "https://api.anthropic.com/v1", "/v1", "/messages"));
    }

    @Test
    void anthropicMessagesStreamsTextIgnoresThinkingAndPutsSystemTopLevel() {
        try (AnthropicLlmEngine llm =
                new AnthropicLlmEngine(baseUrl, "sk-ant-secret", "claude-test")) {
            Map<String, Object> opts =
                    Map.of(
                            "system",
                            "你是简洁助手",
                            "messages",
                            List.of(
                                    Map.of("role", "system", "content", "附加规则"),
                                    Map.of("role", "user", "content", "上一句"),
                                    Map.of("role", "assistant", "content", "上一答")));
            List<TelaFatiEvent> events =
                    FlowCollectors.collectList(llm.chatStream("你好", opts), Duration.ofSeconds(5));
            long doneCount = events.stream().filter(LlmDoneEvent.class::isInstance).count();
            assertEquals(1, doneCount, "LlmDoneEvent 必须恰好一次");
            LlmDoneEvent done =
                    events.stream()
                            .filter(LlmDoneEvent.class::isInstance)
                            .map(LlmDoneEvent.class::cast)
                            .findFirst()
                            .orElseThrow();
            assertEquals("你好世界", done.fullText(), "thinking_delta 不应混入正文");
            assertEquals("end_turn", done.finishReason());

            assertEquals("/v1/messages", capturedPath.get());
            assertEquals("sk-ant-secret", capturedKeyHeader);
            assertEquals("2023-06-01", capturedVersionHeader);
            Map<String, Object> req = Json.parseObject(capturedBody.get());
            assertEquals("你是简洁助手\n附加规则", req.get("system"));
            assertEquals(Boolean.TRUE, req.get("stream"));
            assertTrue(req.get("max_tokens") instanceof Number);
            for (Object item : Json.asList(req.get("messages"))) {
                String role = Json.str(Json.asObject(item).get("role"), "");
                assertTrue(
                        role.equals("user") || role.equals("assistant"),
                        "messages 内不得有 system role");
            }
            assertEquals("你好世界", llm.chat("再来一次", Map.of()));
        }
    }

    @Test
    void anthropicHttp401AndSseErrorPropagateWithoutLeakingKey() {
        responseMode = "401";
        try (AnthropicLlmEngine llm = new AnthropicLlmEngine(baseUrl, "sk-ant-supersecret", "m")) {
            CompletionException ex =
                    assertThrows(CompletionException.class, () -> llm.chat("hi", Map.of()));
            String msg = ex.getCause().getMessage();
            assertTrue(msg.contains("invalid x-api-key"), msg);
            assertTrue(msg.contains("401"), msg);
            assertFalse(msg.contains("sk-ant-supersecret"), "异常消息绝不能泄露 API Key");
        }

        responseMode = "sse-error";
        try (AnthropicLlmEngine llm = new AnthropicLlmEngine(baseUrl, "sk-ant-supersecret", "m")) {
            CompletionException ex =
                    assertThrows(CompletionException.class, () -> llm.chat("hi", Map.of()));
            assertTrue(ex.getCause().getMessage().contains("Overloaded"));
        }
    }

    @Test
    void anthropicNullPromptUsesExistingMessagesWithoutAppendingUserTurn() {
        try (AnthropicLlmEngine llm =
                new AnthropicLlmEngine(baseUrl, "sk-ant-secret", "claude-test")) {
            Map<String, Object> opts =
                    Map.of(
                            "messages",
                            List.of(
                                    Map.of("role", "user", "content", "上一句"),
                                    Map.of("role", "assistant", "content", "上一答")));
            List<TelaFatiEvent> events =
                    FlowCollectors.collectList(llm.chatStream(null, opts), Duration.ofSeconds(5));
            assertEquals(
                    1, events.stream().filter(LlmDoneEvent.class::isInstance).count(), "应正常完成");
            Map<String, Object> req = Json.parseObject(capturedBody.get());
            List<Object> messages = Json.asList(req.get("messages"));
            assertEquals(2, messages.size(), "prompt=null 时不得再追加空 user 消息");
            assertEquals("user", Json.str(Json.asObject(messages.get(0)).get("role"), ""));
            assertEquals("上一句", Json.str(Json.asObject(messages.get(0)).get("content"), ""));
            assertEquals("assistant", Json.str(Json.asObject(messages.get(1)).get("role"), ""));
        }
    }

    @Test
    void anthropicNullPromptWithoutMessagesFails() {
        try (AnthropicLlmEngine llm =
                new AnthropicLlmEngine(baseUrl, "sk-ant-secret", "claude-test")) {
            IllegalArgumentException ex =
                    assertThrows(
                            IllegalArgumentException.class, () -> llm.chatStream(null, Map.of()));
            assertTrue(ex.getMessage().contains("messages"), ex.getMessage());
            assertFalse(ex.getMessage().contains("sk-ant-secret"));
        }
    }

    @Test
    void anthropicNullPromptWithOnlySystemOrBlankMessagesFails() {
        try (AnthropicLlmEngine llm =
                new AnthropicLlmEngine(baseUrl, "sk-ant-secret", "claude-test")) {
            Map<String, Object> opts =
                    Map.of(
                            "messages",
                            List.of(
                                    Map.of("role", "system", "content", "系统提示"),
                                    Map.of("role", "user", "content", "")));
            IllegalArgumentException ex =
                    assertThrows(IllegalArgumentException.class, () -> llm.chatStream(null, opts));
            assertTrue(ex.getMessage().contains("messages"), ex.getMessage());
        }
    }
}
