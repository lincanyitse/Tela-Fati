package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CloudTtsEngineTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private HttpServer server;
    private String httpBase;
    private final AtomicReference<Map<String, Object>> lastBody = new AtomicReference<>();
    private final Map<String, String> lastHeaders = new ConcurrentHashMap<>();
    private final AtomicInteger requestCount = new AtomicInteger();
    private final AtomicInteger urlDownloadCount = new AtomicInteger();
    private final AtomicReference<List<String>> paths = new AtomicReference<>(new ArrayList<>());
    private volatile String mode = "default";

    private static final byte[] PCM_24K = TestAudioFixtures.sinePcm(24000, 440, 0.5);
    private static final byte[] MP3_24K = TestAudioFixtures.mp3Of(PCM_24K, 24000);

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        httpBase = "http://127.0.0.1:" + server.getAddress().getPort();
        requestCount.set(0);
        urlDownloadCount.set(0);
        paths.set(new ArrayList<>());
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        paths.getAndUpdate(list -> {
            List<String> copy = new ArrayList<>(list);
            copy.add(path);
            return copy;
        });
        if (path.equals("/should-not-download.wav")) {
            urlDownloadCount.incrementAndGet();
            byte[] dummy = new byte[128];
            ex.sendResponseHeaders(200, dummy.length);
            ex.getResponseBody().write(dummy);
            ex.close();
            return;
        }
        requestCount.incrementAndGet();
        Map<String, Object> json =
                Json.parseObject(
                        new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        lastBody.set(json);
        ex.getRequestHeaders().forEach((k, v) -> lastHeaders.put(k.toLowerCase(), v.get(0)));

        if (path.equals("/v1/audio/speech")) {
            handleOpenAiSpeech(ex, json);
        } else if (path.contains("multimodal-generation") || path.contains("SpeechSynthesizer")) {
            handleDashScopeTts(ex, path);
        } else if (path.endsWith("/api/v3/tts/unidirectional/sse")
                || path.endsWith("/custom/v3/sse")) {
            handleVolcTts(ex);
        } else {
            ex.sendResponseHeaders(404, -1);
            ex.close();
        }
    }

    private void handleOpenAiSpeech(HttpExchange ex, Map<String, Object> json) throws IOException {
        String format = Json.str(json.get("response_format"), "mp3");
        if ("mp3".equals(format)) {
            ex.getResponseHeaders().set("Content-Type", "audio/mpeg");
            ex.sendResponseHeaders(200, MP3_24K.length);
            ex.getResponseBody().write(MP3_24K);
            ex.close();
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        int[] sizes = {13, 257, 1024, 99, 4096};
        int offset = 0;
        int i = 0;
        try {
            while (offset < PCM_24K.length) {
                int n = Math.min(sizes[i % sizes.length], PCM_24K.length - offset);
                out.write(PCM_24K, offset, n);
                out.flush();
                offset += n;
                i++;
                Thread.sleep(4);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            ex.close();
        }
    }

    private void handleDashScopeTts(HttpExchange ex, String path) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        if ("ds-error".equals(mode)) {
            writeRaw(
                    out,
                    "data: {\"code\":\"InvalidParameter\",\"message\":\"voice not supported\"}\n\n");
            ex.close();
            return;
        }
        int[] cuts = {0, 301, 5301, 11302, PCM_24K.length};
        for (int i = 0; i < cuts.length - 1; i++) {
            String b64 =
                    Base64.getEncoder()
                            .encodeToString(Arrays.copyOfRange(PCM_24K, cuts[i], cuts[i + 1]));
            Map<String, Object> frame =
                    Map.of(
                            "request_id",
                            "req-1",
                            "output",
                            Map.of("finish_reason", "", "audio", Map.of("data", b64, "url", "")));
            writeRaw(out, "data: " + Json.stringify(frame) + "\n\n");
        }
        String url = httpBase + "/should-not-download.wav";
        Map<String, Object> last =
                Map.of(
                        "request_id",
                        "req-1",
                        "output",
                        Map.of("finish_reason", "stop", "audio", Map.of("data", "", "url", url)));
        writeRaw(out, "data: " + Json.stringify(last) + "\n\n");
        out.flush();
        ex.close();
    }

    private void handleVolcTts(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        if ("volc-fail".equals(mode)) {
            writeSseEvent(out, "352", "{\"code\":0,\"data\":\"\"}");
            writeSseEvent(
                    out,
                    "153",
                    "{\"code\":55000000,\"message\":\"speaker unauthorized for resource\"}");
            ex.close();
            return;
        }
        Map<String, Object> reqParams = Json.asObject(lastBody.get().get("req_params"));
        Map<String, Object> audioParams = Json.asObject(reqParams.get("audio_params"));
        boolean pcm = "pcm".equals(audioParams.get("format"));
        byte[] source = pcm ? PCM_24K : MP3_24K;
        int third = source.length / 3;
        int[] cuts = {0, third, third * 2, source.length};
        for (int i = 0; i < 3; i++) {
            String b64 =
                    Base64.getEncoder()
                            .encodeToString(Arrays.copyOfRange(source, cuts[i], cuts[i + 1]));
            writeSseEvent(out, "352", "{\"code\":0,\"data\":\"" + b64 + "\"}");
        }
        writeSseEvent(out, "351", "{\"code\":0,\"data\":null,\"sentence\":{\"text\":\"字幕\"}}");
        out.write(": ping\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
        writeSseEvent(out, "152", "{\"code\":20000000,\"message\":\"success\"}");
        ex.close();
    }

    private static void writeSseEvent(OutputStream out, String event, String data)
            throws IOException {
        writeRaw(out, "event: " + event + "\r\ndata: " + data + "\r\n\r\n");
    }

    private static void writeRaw(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Test
    void openAiTtsPcmStreamsByteExactAcrossIrregularNetworkChunks() {
        try (OpenAiTtsEngine tts =
                new OpenAiTtsEngine(httpBase, "sk-tts", "gpt-test-tts", "alloy", "pcm")) {
            assertEquals("pcm16", tts.outputEncoding());
            assertEquals(24000, tts.outputSampleRate());
            List<byte[]> chunks =
                    FlowCollectors.collectList(
                            tts.synthesizeStream("你好", Map.of()), Duration.ofSeconds(10));
            assertTrue(chunks.size() >= 3, "应按网络到达分片流式下发而非一次性缓冲");
            byte[] all = TestAudioFixtures.concat(chunks);
            assertArrayEquals(PCM_24K, all);
            assertEquals("pcm", lastBody.get().get("response_format"));
        }
    }

    @Test
    void openAiTtsMp3DecodesToExpectedPitchAndIncludesInstructions() {
        try (OpenAiTtsEngine raw =
                        new OpenAiTtsEngine(
                                httpBase,
                                "sk-tts",
                                "gpt-4o-mini-tts",
                                "alloy",
                                "mp3",
                                "用轻快热情的语气",
                                1.1,
                                Map.of(),
                                HTTP_CLIENT,
                                Duration.ofSeconds(30));
                StreamingTtsEngine pcm = PcmTtsEngine.ensurePcm(raw, 16000)) {
            assertEquals("mp3", raw.outputEncoding());
            byte[] out = pcm.synthesize("你好", Map.of("instructions", "用轻快的语气"));
            TestAudioFixtures.assertDominantHz(out, 16000, 440.0, 15.0);
            assertEquals("用轻快的语气", lastBody.get().get("instructions"));
            assertEquals("mp3", lastBody.get().get("response_format"));
            assertTrue(lastBody.get().containsKey("speed"));
        }
    }

    @Test
    void dashScopeTtsQwen3StreamsPcmWithoutFetchingTailUrl() {
        try (DashScopeTtsEngine tts = new DashScopeTtsEngine(httpBase, "sk-dash", null, null)) {
            assertEquals("pcm16", tts.outputEncoding());
            assertEquals(24000, tts.outputSampleRate());
            byte[] out = tts.synthesize("你好", Map.of());
            assertArrayEquals(PCM_24K, out, "奇数字节边界跨 chunk 对齐后必须逐字节还原原始 PCM");
            assertEquals(1, requestCount.get());
            assertEquals(0, urlDownloadCount.get(), "尾帧 audio.url 绝不应触发额外下载");
            assertEquals("enable", lastHeaders.get("x-dashscope-sse"));
            assertTrue(
                    paths.get()
                            .get(0)
                            .equals("/api/v1/services/aigc/multimodal-generation/generation"));
            Map<String, Object> input = Json.asObject(lastBody.get().get("input"));
            assertEquals("Cherry", input.get("voice"));
            assertEquals("Auto", input.get("language_type"));
            assertFalse(input.containsKey("format"));
        }
    }

    @Test
    void dashScopeTtsSpeechSynthesizerProfileUsesFormatPcmAndSampleRate() {
        try (DashScopeTtsEngine tts =
                new DashScopeTtsEngine(
                        httpBase,
                        "sk-dash",
                        "cosyvoice-v3-flash",
                        "longanyang",
                        "Auto",
                        22050,
                        null,
                        null,
                        Map.of(),
                        Map.of(),
                        HTTP_CLIENT,
                        Duration.ofSeconds(30))) {
            assertEquals(22050, tts.outputSampleRate());
            byte[] out = tts.synthesize("测试", Map.of());
            assertArrayEquals(PCM_24K, out);
            assertEquals("/api/v1/services/audio/tts/SpeechSynthesizer", paths.get().get(0));
            Map<String, Object> input = Json.asObject(lastBody.get().get("input"));
            assertEquals("pcm", input.get("format"));
            assertEquals(22050, ((Number) input.get("sample_rate")).intValue());
            assertEquals("longanyang", input.get("voice"));
        }
    }

    @Test
    void dashScopeTtsErrorCodeTriggersOnErrorNotComplete() {
        mode = "ds-error";
        try (DashScopeTtsEngine tts = new DashScopeTtsEngine(httpBase, "sk-dash", null, null)) {
            CompletionException ex =
                    assertThrows(CompletionException.class, () -> tts.synthesize("你好", Map.of()));
            assertTrue(ex.getCause().getMessage().contains("voice not supported"));
        }
    }

    @Test
    void volcTtsV3SseFramesAndApiKeyModeProduceCleanMp3() {
        Map<String, Object> params = new LinkedHashMap<>();
        try (VolcengineTtsEngine tts =
                        new VolcengineTtsEngine(
                                httpBase + "/api/v3/tts/unidirectional/sse",
                                "volc-api-key-1",
                                null,
                                null,
                                "seed-tts-2.0",
                                "zh_female_test_uranus_bigtts",
                                "mp3",
                                24000,
                                "用温柔的语气说",
                                "happy",
                                1.05,
                                null,
                                Map.of(),
                                HTTP_CLIENT,
                                Duration.ofSeconds(30));
                StreamingTtsEngine pcm = PcmTtsEngine.ensurePcm(tts, 16000)) {
            assertEquals("mp3", tts.outputEncoding());
            byte[] out = pcm.synthesize("你好世界", Map.of());
            TestAudioFixtures.assertDominantHz(out, 16000, 440.0, 15.0);

            assertEquals("volc-api-key-1", lastHeaders.get("x-api-key"));
            assertEquals("seed-tts-2.0", lastHeaders.get("x-api-resource-id"));
            assertNotNull(lastHeaders.get("x-api-request-id"));
            assertNull(lastHeaders.get("x-api-app-id"));
            Map<String, Object> reqParams = Json.asObject(lastBody.get().get("req_params"));
            assertEquals("zh_female_test_uranus_bigtts", reqParams.get("speaker"));
            assertEquals("用温柔的语气说", reqParams.get("voice_instruction"));
            assertEquals("happy", reqParams.get("emotion"));
            assertEquals("你好世界", reqParams.get("text"));
        }
    }

    @Test
    void volcTtsLegacyAuthHeadersAndFailureEvent153() {
        try (VolcengineTtsEngine tts =
                new VolcengineTtsEngine(
                        httpBase + "/api/v3/tts/unidirectional/sse",
                        null,
                        "app-123",
                        "ak-456",
                        null,
                        null,
                        "pcm",
                        24000,
                        null,
                        null,
                        null,
                        null,
                        Map.of(),
                        HTTP_CLIENT,
                        Duration.ofSeconds(30))) {
            byte[] out = tts.synthesize("测试 PCM", Map.of());
            assertEquals("pcm16", tts.outputEncoding());
            assertArrayEquals(PCM_24K, out, "火山 351 字幕帧不得混入 PCM 音频");
            assertEquals("app-123", lastHeaders.get("x-api-app-id"));
            assertEquals("ak-456", lastHeaders.get("x-api-access-key"));
            assertNull(lastHeaders.get("x-api-key"));

            mode = "volc-fail";
            CompletionException ex =
                    assertThrows(CompletionException.class, () -> tts.synthesize("测试", Map.of()));
            assertTrue(ex.getCause().getMessage().contains("speaker unauthorized"));
            assertTrue(ex.getCause().getMessage().contains("55000000"));
        }

        IllegalArgumentException noKey =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                new VolcengineTtsEngine(
                                        "https://example.com",
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        0,
                                        null,
                                        null,
                                        null,
                                        null,
                                        Map.of(),
                                        HTTP_CLIENT,
                                        Duration.ofSeconds(10)));
        assertTrue(noKey.getMessage().contains("api-key"));
    }
}
