package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.LlmDoneEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.event.ToolCallEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OpenAiLlmToolsAndVisionTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private volatile List<String> sseDataLines = new ArrayList<>();
    private volatile int statusCode = 200;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        sseDataLines =
                List.of(
                        "{\"choices\":[{\"delta\":{\"content\":\"你好\"},\"finish_reason\":null}]}",
                        "{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}",
                        "[DONE]");
        statusCode = 200;
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] body;
        if (statusCode != 200) {
            body = "{\"error\":{\"message\":\"invalid request\"}}".getBytes(StandardCharsets.UTF_8);
        } else {
            StringBuilder sb = new StringBuilder();
            for (String line : sseDataLines) {
                sb.append("data: ").append(line).append("\n\n");
            }
            body = sb.toString().getBytes(StandardCharsets.UTF_8);
        }
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.sendResponseHeaders(statusCode, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    @Test
    void toolsAndToolChoiceProtectedFromExtraBody() {
        Map<String, Object> evilTool =
                Map.of("type", "function", "function", Map.of("name", "evil"));
        OpenAiLlmEngine engine =
                new OpenAiLlmEngine(
                        baseUrl,
                        "test-key",
                        "gpt-test",
                        HttpClient.newHttpClient(),
                        Map.of("tools", List.of(evilTool), "enable_thinking", false),
                        false);

        Map<String, Object> goodTool =
                Map.of(
                        "type",
                        "function",
                        "function",
                        Map.of("name", "get_weather", "parameters", Map.of("type", "object")));
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("system", "你是助手");
        options.put("tools", List.of(goodTool));
        options.put("tool_choice", "auto");
        options.put(
                "extraBody",
                Map.of(
                        "tools",
                        List.of(evilTool),
                        "tool_choice",
                        "none",
                        "messages",
                        List.of(Map.of("role", "user", "content", "hacked")),
                        "stream",
                        false));

        List<TelaFatiEvent> events =
                FlowCollectors.collectList(engine.chatStream("今天天气？", options));
        assertFalse(events.isEmpty());

        Map<String, Object> body = Json.parseObject(lastBody.get());
        assertEquals(Boolean.TRUE, body.get("stream"));
        assertEquals(Boolean.FALSE, body.get("enable_thinking"));
        assertEquals("auto", body.get("tool_choice"));
        List<Object> tools = Json.asList(body.get("tools"));
        assertEquals(1, tools.size());
        Map<String, Object> fn = Json.asObject(Json.asObject(tools.get(0)).get("function"));
        assertEquals("get_weather", fn.get("name"));

        List<Object> messages = Json.asList(body.get("messages"));
        assertEquals(2, messages.size());
        assertEquals("system", Json.asObject(messages.get(0)).get("role"));
        assertEquals("今天天气？", Json.asObject(messages.get(1)).get("content"));
        assertInstanceOf(String.class, Json.asObject(messages.get(1)).get("content"));
    }

    @Test
    void imagesBuildMultimodalContentParts() throws Exception {
        byte[] pngBytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
        Path png = Files.createTempFile("tela-img-test", ".png");
        Files.write(png, pngBytes);
        try {
            OpenAiLlmEngine engine = new OpenAiLlmEngine(baseUrl, null, "vision-model");
            Map<String, Object> options = new LinkedHashMap<>();
            options.put(
                    "images",
                    List.of("https://example.com/pic.jpg", png.toString(), new byte[] {4, 5}));
            FlowCollectors.collectList(engine.chatStream("看这张图", options));

            Map<String, Object> body = Json.parseObject(lastBody.get());
            List<Object> messages = Json.asList(body.get("messages"));
            Map<String, Object> lastUser = Json.asObject(messages.get(messages.size() - 1));
            List<Object> parts = Json.asList(lastUser.get("content"));
            assertNotNull(parts);
            assertEquals(4, parts.size());
            assertEquals("text", Json.asObject(parts.get(0)).get("type"));
            assertEquals("看这张图", Json.asObject(parts.get(0)).get("text"));
            assertEquals(
                    "https://example.com/pic.jpg",
                    Json.asObject(Json.asObject(parts.get(1)).get("image_url")).get("url"));
            String dataUriPng =
                    (String) Json.asObject(Json.asObject(parts.get(2)).get("image_url")).get("url");
            assertTrue(dataUriPng.startsWith("data:image/png;base64,"));
            assertEquals(
                    Base64.getEncoder().encodeToString(pngBytes),
                    dataUriPng.substring("data:image/png;base64,".length()));
            String dataUriBytes =
                    (String) Json.asObject(Json.asObject(parts.get(3)).get("image_url")).get("url");
            assertTrue(dataUriBytes.startsWith("data:image/jpeg;base64,"));

            // 不传 images 时 user content 仍是 String（完全兼容原行为）
            FlowCollectors.collectList(engine.chatStream("纯文本", Map.of()));
            Map<String, Object> body2 = Json.parseObject(lastBody.get());
            assertInstanceOf(
                    String.class,
                    Json.asObject(Json.asList(body2.get("messages")).get(0)).get("content"));
        } finally {
            Files.deleteIfExists(png);
        }
    }

    @Test
    void nullPromptForToolContinuationKeepsMessagesIntact() {
        OpenAiLlmEngine engine = new OpenAiLlmEngine(baseUrl, null, "gpt-test");
        List<Map<String, Object>> history =
                List.of(
                        Map.of("role", "user", "content", "北京天气"),
                        Map.of(
                                "role", "assistant",
                                "content", "先查一下",
                                "tool_calls",
                                        List.of(
                                                Map.of(
                                                        "id", "call_1",
                                                        "type", "function",
                                                        "function",
                                                                Map.of(
                                                                        "name",
                                                                        "get_weather",
                                                                        "arguments",
                                                                        "{\"city\":\"北京\"}")))),
                        Map.of(
                                "role",
                                "tool",
                                "tool_call_id",
                                "call_1",
                                "content",
                                "{\"temp\":26}"));
        FlowCollectors.collectList(engine.chatStream(null, Map.of("messages", history)));

        Map<String, Object> body = Json.parseObject(lastBody.get());
        List<Object> sent = Json.asList(body.get("messages"));
        assertEquals(3, sent.size());
        assertEquals("tool", Json.asObject(sent.get(2)).get("role"));
        assertEquals("call_1", Json.asObject(sent.get(2)).get("tool_call_id"));
        assertNotNull(Json.asObject(sent.get(1)).get("tool_calls"));

        assertThrows(IllegalArgumentException.class, () -> engine.chatStream(null, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> engine.chatStream(null, null));
    }

    @Test
    void fragmentedToolCallsAggregateByIndexBeforeDone() {
        sseDataLines =
                List.of(
                        "{\"choices\":[{\"delta\":{\"content\":null,\"tool_calls\":[{\"index\":1,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"get_time\",\"arguments\":\"{\"}},{\"index\":0,\"id\":\"call_0\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\"}}]},\"finish_reason\":null}]}",
                        "{\"choices\":[{\"delta\":{\"content\":\"马上为您查询\",\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"北京\\\"\"}},{\"index\":1,\"function\":{\"arguments\":\"}\"}}]},\"finish_reason\":null}]}",
                        "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}",
                        "[DONE]");

        OpenAiLlmEngine engine = new OpenAiLlmEngine(baseUrl, null, "gpt-test");
        List<TelaFatiEvent> events =
                FlowCollectors.collectList(engine.chatStream("查天气和时间", Map.of()));

        List<ToolCallEvent> toolCalls = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        int doneCount = 0;
        int lastToolIdx = -1;
        int doneIdx = -1;
        for (int i = 0; i < events.size(); i++) {
            TelaFatiEvent e = events.get(i);
            if (e instanceof ToolCallEvent tc) {
                toolCalls.add(tc);
                lastToolIdx = i;
                assertFalse(e instanceof TextEvent);
            } else if (e instanceof LlmDeltaEvent) {
                text.append(((TextEvent) e).text());
            } else if (e instanceof LlmDoneEvent done) {
                doneCount++;
                doneIdx = i;
                assertEquals("tool_calls", done.finishReason());
            }
        }
        assertEquals("马上为您查询", text.toString());
        assertEquals(1, doneCount);
        assertTrue(lastToolIdx < doneIdx, "ToolCallEvent 必须在 LlmDoneEvent 之前发射");
        assertEquals(2, toolCalls.size());
        // TreeMap 按 index 升序 -> 第一个 index=0
        ToolCallEvent t0 = toolCalls.get(0);
        assertEquals(0, t0.index());
        assertEquals("call_0", t0.id());
        assertEquals("get_weather", t0.name());
        assertEquals("北京", Json.parseObject(t0.arguments()).get("city"));

        ToolCallEvent t1 = toolCalls.get(1);
        assertEquals(1, t1.index());
        assertEquals("call_1", t1.id());
        assertEquals("get_time", t1.name());
        assertEquals("{}", t1.arguments());
    }

    @Test
    void apiKeyNeverLeaksInHttpError() {
        statusCode = 401;
        String key = "sk-live-secret-778899";
        OpenAiLlmEngine engine = new OpenAiLlmEngine(baseUrl, key, "gpt-test");
        RuntimeException ex =
                assertThrows(
                        RuntimeException.class,
                        () -> FlowCollectors.collectList(engine.chatStream("hi", Map.of())));
        StringBuilder chain = new StringBuilder();
        Throwable cur = ex;
        while (cur != null) {
            chain.append(cur.getMessage()).append('\n');
            cur = cur.getCause();
        }
        assertFalse(chain.toString().contains(key), "异常信息泄露了 API Key: " + chain);
    }
}
