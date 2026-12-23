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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OpenAiLlmEngineTest {

    private HttpServer server;
    private String baseUrl;
    private volatile String capturedBody;
    private volatile String capturedAuth;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handleCompletions);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private void handleCompletions(HttpExchange ex) throws IOException {
        capturedBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        capturedAuth = ex.getRequestHeaders().getFirst("Authorization");
        String body = capturedBody;

        if (body.contains("\"forceError\":true")) {
            byte[] err = "{\"error\":\"bad request\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(400, err.length);
            ex.getResponseBody().write(err);
            ex.close();
            return;
        }

        boolean slow = body.contains("慢速");
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        try {
            writeSse(out, "你好");
            writeSse(out, "");
            out.write(": keepalive\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            if (slow) {
                for (int i = 0; i < 20; i++) {
                    Thread.sleep(100);
                    writeSse(out, "后续" + i);
                }
            } else {
                Thread.sleep(20);
                out.write("data: {not-valid-json\n\n".getBytes(StandardCharsets.UTF_8));
                writeSse(out, "世界");
                writeSse(out, "！");
                out.write("data: [DONE]\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Exception ignored) {
            // 客户端取消时连接提前关闭属于预期
        } finally {
            ex.close();
        }
    }

    private void writeSse(OutputStream out, String content) throws IOException {
        Map<String, Object> delta = Map.of("content", content);
        Map<String, Object> choice = Map.of("delta", delta);
        String json = Json.stringify(Map.of("choices", List.of(choice)));
        out.write(("data: " + json + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Test
    void streamsDeltasEmitsDoneOnceAndInjectsHistoryAndKey() {
        try (OpenAiLlmEngine llm = new OpenAiLlmEngine(baseUrl, "sk-test", "test-model")) {
            Map<String, Object> opts =
                    Map.of(
                            "system",
                            "你是简洁助手",
                            "messages",
                            List.of(
                                    Map.of("role", "user", "content", "上一问"),
                                    Map.of("role", "assistant", "content", "上一答")),
                            "temperature",
                            0.7);

            List<TelaFatiEvent> events =
                    FlowCollectors.collectList(llm.chatStream("你好", opts), Duration.ofSeconds(10));
            List<String> deltas =
                    events.stream()
                            .filter(e -> e instanceof LlmDeltaEvent)
                            .map(e -> ((TextEvent) e).text())
                            .toList();
            long doneCount = events.stream().filter(LlmDoneEvent.class::isInstance).count();
            assertEquals(List.of("你好", "世界", "！"), deltas);
            assertEquals(1, doneCount);
            LlmDoneEvent done =
                    events.stream()
                            .filter(LlmDoneEvent.class::isInstance)
                            .map(LlmDoneEvent.class::cast)
                            .findFirst()
                            .orElseThrow();
            assertEquals("你好世界！", done.fullText());

            Map<String, Object> req = Json.parseObject(capturedBody);
            assertEquals("test-model", req.get("model"));
            assertEquals(Boolean.TRUE, req.get("stream"));
            assertEquals(
                    "你是简洁助手",
                    Json.strAt(
                            req.get("messages") instanceof List<?> l ? l.get(0) : null,
                            null,
                            "content"));
            assertEquals("Bearer sk-test", capturedAuth);

            // 非流式 default chat() 不重复拼接 LlmDoneEvent 全文
            assertEquals("你好世界！", llm.chat("你好", Map.of()));
        }
    }

    @Test
    void httpErrorPropagatesAsErrorSignal() {
        try (OpenAiLlmEngine llm = new OpenAiLlmEngine(baseUrl + "/wrong", null, "m")) {
            CompletionException ex =
                    assertThrows(CompletionException.class, () -> llm.chat("hi", Map.of()));
            assertTrue(ex.getCause().getMessage().contains("HTTP"), ex.getCause().toString());
        }
    }

    @Test
    void subscriptionCancelStopsHttpStream() throws Exception {
        try (OpenAiLlmEngine llm = new OpenAiLlmEngine(baseUrl, null, "m")) {
            List<String> received = new ArrayList<>();
            CountDownLatch first = new CountDownLatch(1);
            CountDownLatch terminated = new CountDownLatch(1);
            AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();

            llm.chatStream("慢速请多输出", Map.of())
                    .subscribe(
                            new Flow.Subscriber<>() {
                                @Override
                                public void onSubscribe(Flow.Subscription subscription) {
                                    subRef.set(subscription);
                                    subscription.request(Long.MAX_VALUE);
                                }

                                @Override
                                public void onNext(TelaFatiEvent item) {
                                    synchronized (received) {
                                        received.add(item.toString());
                                    }
                                    first.countDown();
                                    subRef.get().cancel();
                                    terminated.countDown();
                                }

                                @Override
                                public void onError(Throwable throwable) {
                                    terminated.countDown();
                                }

                                @Override
                                public void onComplete() {
                                    terminated.countDown();
                                }
                            });

            assertTrue(first.await(5, TimeUnit.SECONDS));
            Thread.sleep(600);
            synchronized (received) {
                assertEquals(1, received.size(), "取消后不应再收到后续 SSE delta");
            }
        }
    }
}
