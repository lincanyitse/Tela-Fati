package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "tela.fati.realtime.enabled=true",
            "spring.main.web-application-type=servlet",
            "tela.fati.tts.provider=edge"
        })
class RealtimeLargeMessageIntegrationTest {

    @LocalServerPort int port;

    @Test
    void sessionUpdateLargerThanTomcatDefaultBufferStaysConnected() throws Exception {
        String instructions = "x".repeat(12_000);
        String payload =
                "{\"type\":\"session.update\",\"session\":{\"instructions\":\""
                        + instructions
                        + "\"}}";
        assertTrue(payload.getBytes(StandardCharsets.UTF_8).length > 8192);

        CopyOnWriteArrayList<String> inbound = new CopyOnWriteArrayList<>();
        CountDownLatch updated = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        HttpClient client = HttpClient.newHttpClient();
        WebSocket ws =
                client.newWebSocketBuilder()
                        .buildAsync(
                                URI.create("ws://127.0.0.1:" + port + "/v1/realtime"),
                                listener(
                                        msg -> {
                                            inbound.add(msg);
                                            if (msg.contains("session.updated"))
                                                updated.countDown();
                                        },
                                        closed))
                        .get(10, TimeUnit.SECONDS);

        try {
            ws.sendText(payload, true).get(10, TimeUnit.SECONDS);
            assertTrue(
                    updated.await(5, TimeUnit.SECONDS),
                    "超过 8KB 的 session.update 应被接受并回 session.updated，实际收到: " + inbound);
            assertEquals(1L, closed.getCount(), "连接不应因大消息被关闭");
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        }
    }

    @Test
    void audioAppendLargerThanTomcatDefaultBufferStaysConnected() throws Exception {
        byte[] pcm = new byte[24_000]; // 0.5s 24kHz PCM16，Base64 后远超 8KB
        String audio = Base64.getEncoder().encodeToString(pcm);
        String payload = "{\"type\":\"input_audio_buffer.append\",\"audio\":\"" + audio + "\"}";
        assertTrue(payload.length() > 8192);

        CountDownLatch created = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        HttpClient client = HttpClient.newHttpClient();
        WebSocket ws =
                client.newWebSocketBuilder()
                        .buildAsync(
                                URI.create("ws://127.0.0.1:" + port + "/v1/realtime"),
                                listener(
                                        msg -> {
                                            if (msg.contains("session.created"))
                                                created.countDown();
                                        },
                                        closed))
                        .get(10, TimeUnit.SECONDS);

        try {
            assertTrue(created.await(5, TimeUnit.SECONDS));
            ws.sendText(payload, true).get(10, TimeUnit.SECONDS);
            assertFalse(
                    closed.await(1, TimeUnit.SECONDS),
                    "超过 8KB 的 input_audio_buffer.append 不得以 1009 断开");
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        }
    }

    private static WebSocket.Listener listener(Consumer<String> onMessage, CountDownLatch closed) {
        return new WebSocket.Listener() {
            private final StringBuilder buf = new StringBuilder();

            @Override
            public void onOpen(WebSocket webSocket) {
                webSocket.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                buf.append(data);
                if (last) {
                    onMessage.accept(buf.toString());
                    buf.setLength(0);
                }
                webSocket.request(1);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                closed.countDown();
                return CompletableFuture.completedFuture(null);
            }
        };
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {

        @Bean
        AsrEngine asrEngine() {
            return new AsrEngine() {
                @Override
                public String transcribe(SpeechSegment segment) {
                    return "";
                }

                @Override
                public String name() {
                    return "test-asr";
                }

                @Override
                public boolean isRunning() {
                    return true;
                }

                @Override
                public void close() {}
            };
        }

        @Bean
        StreamingLlmEngine llmEngine() {
            return new StreamingLlmEngine() {
                @Override
                public Flow.Publisher<TelaFatiEvent> chatStream(
                        String prompt, Map<String, Object> options) {
                    return FlowPublishers.of(new LlmDeltaEvent("ok"));
                }

                @Override
                public String name() {
                    return "test-llm";
                }

                @Override
                public boolean isRunning() {
                    return true;
                }

                @Override
                public void close() {}
            };
        }

        @Bean
        StreamingTtsEngine ttsEngine() {
            return new StreamingTtsEngine() {
                @Override
                public Flow.Publisher<byte[]> synthesizeStream(
                        String text, Map<String, Object> options) {
                    return FlowPublishers.of(new byte[640]);
                }

                @Override
                public String name() {
                    return "test-tts";
                }

                @Override
                public boolean isRunning() {
                    return true;
                }

                @Override
                public void close() {}
            };
        }
    }
}
