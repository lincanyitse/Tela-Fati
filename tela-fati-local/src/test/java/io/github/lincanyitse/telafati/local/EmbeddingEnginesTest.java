package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.lincanyitse.telafati.json.Json;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EmbeddingEnginesTest {

    private static final String FAKE_KEY = "sk-test-embed-key-12345";
    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private HttpServer server;
    private String base;
    private final AtomicInteger requestCount = new AtomicInteger();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private volatile int responseStatus = 200;
    private volatile String responseBody = "";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                ex -> {
                    requestCount.incrementAndGet();
                    lastPath.set(ex.getRequestURI().getPath());
                    lastAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
                    lastBody.set(
                            new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(responseStatus, bytes.length);
                    try (OutputStream out = ex.getResponseBody()) {
                        out.write(bytes);
                    } catch (IOException ignored) {
                        // 客户端已关闭
                    } finally {
                        ex.close();
                    }
                });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        requestCount.set(0);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void openAiEmbeddingSendsExpectedRequestAndParsesSingleVector() throws Exception {
        responseBody =
                "{\"data\":[{\"index\":0,\"embedding\":[0.5,-0.25,1.0]}],\"model\":\"text-embedding-3-small\"}";
        try (OpenAiEmbeddingEngine engine =
                new OpenAiEmbeddingEngine(
                        base,
                        FAKE_KEY,
                        "text-embedding-3-small",
                        64,
                        Map.of(),
                        HTTP_CLIENT,
                        Duration.ofSeconds(10))) {
            float[] v = engine.embed("你好");
            assertArrayEquals(new float[] {0.5f, -0.25f, 1.0f}, v);
            assertEquals("/v1/embeddings", lastPath.get());
            assertEquals("Bearer " + FAKE_KEY, lastAuth.get());
            Map<String, Object> body = Json.parseObject(lastBody.get());
            assertEquals("text-embedding-3-small", body.get("model"));
            assertEquals("你好", body.get("input"));
            assertEquals("float", body.get("encoding_format"));
            assertEquals(64, ((Number) body.get("dimensions")).intValue());
            assertEquals(64, engine.dimensions());
            assertEquals("openai-embedding", engine.name());
            assertTrue(engine.isRunning());
        }
    }

    @Test
    void openAiEmbeddingOmitsDimensionsWhenNotPositiveAndParsesBatchByIndex() {
        responseBody =
                "{\"data\":["
                        + "{\"index\":1,\"embedding\":[0.0,2.0]},"
                        + "{\"index\":0,\"embedding\":[1.0,0.0]}"
                        + "]}";
        try (OpenAiEmbeddingEngine engine = new OpenAiEmbeddingEngine(base, null, "custom-model")) {
            List<float[]> vectors = engine.embedBatch(List.of("a", "b"));
            assertEquals(2, vectors.size());
            assertArrayEquals(new float[] {1.0f, 0.0f}, vectors.get(0));
            assertArrayEquals(new float[] {0.0f, 2.0f}, vectors.get(1));
            Map<String, Object> body = Json.parseObject(lastBody.get());
            assertFalse(body.containsKey("dimensions"), "dimensions<=0 时不应下发");
            assertEquals(-1, engine.dimensions());
            assertNull(lastAuth.get(), "apiKey 为空不应发 Authorization");
        }
    }

    @Test
    void openAiEmbeddingEmptyTextReturnsEmptyVectorWithoutRequest() throws Exception {
        try (OpenAiEmbeddingEngine engine = new OpenAiEmbeddingEngine(base, FAKE_KEY, null)) {
            assertArrayEquals(new float[0], engine.embed(""));
            List<float[]> batch = engine.embedBatch(List.of("", ""));
            assertEquals(2, batch.size());
            assertArrayEquals(new float[0], batch.get(0));
            assertArrayEquals(new float[0], batch.get(1));
            assertTrue(engine.embedBatch(List.of()).isEmpty());
            assertEquals(0, requestCount.get());
        }
    }

    @Test
    void openAiEmbeddingHttpErrorIncludesMessageAndNeverLeaksKey() {
        responseStatus = 401;
        responseBody = "{\"error\":{\"message\":\"invalid key for embedding\",\"code\":\"Auth\"}}";
        try (OpenAiEmbeddingEngine engine = new OpenAiEmbeddingEngine(base, FAKE_KEY, null)) {
            IllegalStateException ex =
                    assertThrows(IllegalStateException.class, () -> engine.embed("hi"));
            assertTrue(ex.getMessage().contains("401"), ex.getMessage());
            assertTrue(ex.getMessage().contains("invalid key for embedding"), ex.getMessage());
            assertFalse(ex.getMessage().contains(FAKE_KEY));
            assertFalse(ex.getMessage().toLowerCase().contains("authorization"));
        }
    }

    @Test
    void openAiEmbeddingRejectsUnsupportedFormatAndMissingData() {
        responseBody = "{\"data\":[{\"index\":0,\"embedding\":\"YWJj\"}]}";
        try (OpenAiEmbeddingEngine engine = new OpenAiEmbeddingEngine(base, null, null)) {
            IllegalStateException ex =
                    assertThrows(IllegalStateException.class, () -> engine.embed("hi"));
            assertTrue(ex.getMessage().contains("float"), ex.getMessage());
        }
        responseBody = "{\"object\":\"list\"}";
        try (OpenAiEmbeddingEngine engine = new OpenAiEmbeddingEngine(base, null, null)) {
            assertThrows(IllegalStateException.class, () -> engine.embed("hi"));
        }
        responseBody = "{\"data\":[{\"index\":0,\"embedding\":[1.0]}]}";
        try (OpenAiEmbeddingEngine engine = new OpenAiEmbeddingEngine(base, null, null)) {
            IllegalStateException ex =
                    assertThrows(
                            IllegalStateException.class,
                            () -> engine.embedBatch(List.of("a", "b")));
            assertTrue(ex.getMessage().contains("数量不匹配"), ex.getMessage());
        }
    }

    @Test
    void openAiEmbeddingClosedEngineThrows() {
        OpenAiEmbeddingEngine engine = new OpenAiEmbeddingEngine(base, null, null);
        engine.close();
        assertFalse(engine.isRunning());
        assertThrows(IllegalStateException.class, () -> engine.embed("hi"));
        assertThrows(IllegalStateException.class, () -> engine.embedBatch(List.of("hi")));
    }

    @Test
    void ollamaEmbeddingUsesNativeApiEmbedAndParsesVectors() {
        responseBody = "{\"model\":\"bge-m3\",\"embeddings\":[[0.1,0.2,0.3],[0.4,0.5,0.6]]}";
        try (OllamaEmbeddingEngine engine =
                new OllamaEmbeddingEngine(base, "bge-m3", HTTP_CLIENT, Duration.ofSeconds(10))) {
            List<float[]> batch = engine.embedBatch(List.of("a", "b"));
            assertEquals(2, batch.size());
            assertArrayEquals(new float[] {0.1f, 0.2f, 0.3f}, batch.get(0));
            assertArrayEquals(new float[] {0.4f, 0.5f, 0.6f}, batch.get(1));
            assertEquals("/api/embed", lastPath.get());
            assertNull(lastAuth.get());
            Map<String, Object> body = Json.parseObject(lastBody.get());
            assertEquals("bge-m3", body.get("model"));
            assertTrue(body.get("input") instanceof List);
            assertEquals(-1, engine.dimensions());
            assertEquals("ollama-embedding", engine.name());
        }
    }

    @Test
    void ollamaEmbeddingSingleTextAndErrorPaths() {
        responseBody = "{\"embeddings\":[[1.0,2.0]]}";
        try (OllamaEmbeddingEngine engine = new OllamaEmbeddingEngine(base, null)) {
            assertArrayEquals(new float[] {1.0f, 2.0f}, engine.embed("hello"));
            Map<String, Object> body = Json.parseObject(lastBody.get());
            assertEquals("hello", body.get("input"));
            assertEquals(OllamaEmbeddingEngine.DEFAULT_MODEL, body.get("model"));
        }

        responseBody = "{\"error\":\"model not found\"}";
        try (OllamaEmbeddingEngine engine = new OllamaEmbeddingEngine(base, "missing")) {
            IllegalStateException ex =
                    assertThrows(IllegalStateException.class, () -> engine.embed("x"));
            assertTrue(ex.getMessage().contains("embeddings"), ex.getMessage());
        }

        responseStatus = 500;
        responseBody = "server exploded";
        try (OllamaEmbeddingEngine engine = new OllamaEmbeddingEngine(base, null)) {
            IllegalStateException ex =
                    assertThrows(IllegalStateException.class, () -> engine.embed("x"));
            assertTrue(ex.getMessage().contains("500"), ex.getMessage());
        }
    }

    @Test
    void ollamaEndpointResolutionHandlesBaseVariants() {
        List<String> paths = new ArrayList<>();
        responseBody = "{\"embeddings\":[[1.0]]}";
        for (String suffix : List.of("", "/v1", "/api", "/api/embed")) {
            try (OllamaEmbeddingEngine engine = new OllamaEmbeddingEngine(base + suffix, null)) {
                engine.embed("x");
                paths.add(lastPath.get());
            }
        }
        assertEquals(List.of("/api/embed", "/api/embed", "/api/embed", "/api/embed"), paths);
    }
}
