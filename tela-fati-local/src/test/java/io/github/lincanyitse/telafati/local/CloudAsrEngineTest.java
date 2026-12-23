package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.audio.WavFile;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CloudAsrEngineTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<byte[]> lastRawRequest = new AtomicReference<>();
    private volatile String lastContentType;
    private volatile String lastAuth;
    private volatile String asrMode = "default";
    private volatile Map<String, Object> lastJson;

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
        byte[] body = ex.getRequestBody().readAllBytes();
        lastRawRequest.set(body);
        lastContentType = ex.getRequestHeaders().getFirst("Content-Type");
        lastAuth = ex.getRequestHeaders().getFirst("Authorization");

        if ("error".equals(asrMode)) {
            byte[] err =
                    "{\"error\":{\"message\":\"invalid audio format\"}}"
                            .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(400, err.length);
            ex.getResponseBody().write(err);
            ex.close();
            return;
        }

        if (ex.getRequestURI().getPath().contains("transcriptions")) {
            byte[] resp = "{\"text\":\"你好，世界。\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
            return;
        }

        lastJson = Json.parseObject(new String(body, StandardCharsets.UTF_8));
        boolean stream = Boolean.TRUE.equals(lastJson.get("stream"));
        if (!stream) {
            Object content;
            if ("array".equals(asrMode)) content = List.of(Map.of("text", "数组结果"));
            else if ("jsonstr".equals(asrMode)) content = "{\"text\":\"内嵌结果\"}";
            else content = "今天天气不错";
            Map<String, Object> respMap =
                    Map.of(
                            "choices",
                            List.of(
                                    Map.of(
                                            "message",
                                            Map.of("role", "assistant", "content", content))));
            byte[] resp = Json.stringify(respMap).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
            return;
        }

        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        writeSse(out, "今天");
        writeSse(out, "天气");
        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
        ex.close();
    }

    private static void writeSse(OutputStream out, String content) throws IOException {
        Map<String, Object> chunk =
                Map.of("choices", List.of(Map.of("delta", Map.of("content", content))));
        out.write(("data: " + Json.stringify(chunk) + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static SpeechSegment segment24000() {
        byte[] pcm = TestAudioFixtures.sinePcm(24000, 440, 0.12);
        return new SpeechSegment(pcm, 24000, 0, 120);
    }

    @Test
    void openAiAsrUploadsMultipartWavWithExactPcmAndParsesText() {
        SpeechSegment seg = segment24000();
        try (OpenAiAsrEngine asr =
                new OpenAiAsrEngine(baseUrl, "sk-asr-key", "whisper-large-v3-turbo")) {
            String text = asr.transcribe(seg);
            assertEquals("你好，世界。", text);
            assertEquals("Bearer sk-asr-key", lastAuth);
            assertTrue(lastContentType.startsWith("multipart/form-data; boundary="));

            Map<String, Object> parts = parseMultipart(lastContentType, lastRawRequest.get());
            String modelPart = new String((byte[]) parts.get("model"), StandardCharsets.UTF_8);
            assertEquals("whisper-large-v3-turbo", modelPart);
            byte[] wavBytes = (byte[]) parts.get("file");
            WavFile.WavData parsed = WavFile.parse(wavBytes);
            assertEquals(24000, parsed.sampleRate());
            assertEquals(1, parsed.channels());
            assertArrayEquals(seg.pcm(), parsed.pcm(), "multipart 上传的 WAV 内 PCM 必须与输入逐字节一致");
        }
    }

    @Test
    void openAiAsrErrorIncludesStatusAndServerMessage() {
        asrMode = "error";
        try (OpenAiAsrEngine asr = new OpenAiAsrEngine(baseUrl, null, "m")) {
            IllegalStateException ex =
                    assertThrows(IllegalStateException.class, () -> asr.transcribe(segment24000()));
            assertTrue(ex.getMessage().contains("400"));
            assertTrue(ex.getMessage().contains("invalid audio format"));
        }
    }

    @Test
    void dashScopeAsrNonStreamEncodesDataUriAndParsesContentVariants() {
        SpeechSegment seg = segment24000();
        try (DashScopeAsrEngine asr = new DashScopeAsrEngine(baseUrl, "sk-dash", null)) {
            String text = asr.transcribe(seg);
            assertEquals("今天天气不错", text);
            assertEquals("sk-dash", lastAuth.replace("Bearer ", ""));
            assertEquals("qwen3-asr-flash", lastJson.get("model"));
            assertEquals(Boolean.FALSE, lastJson.get("stream"));
            assertEquals(Boolean.TRUE, Json.at(lastJson, "asr_options", "enable_itn"));

            String dataUri =
                    Json.strAt(
                            lastJson, null, "messages", "0", "content", "0", "input_audio", "data");
            assertTrue(dataUri.startsWith("data:audio/wav;base64,"));
            String b64 = dataUri.substring("data:audio/wav;base64,".length());
            byte[] wav = Base64.getDecoder().decode(b64);
            WavFile.WavData parsed = WavFile.parse(wav);
            assertEquals(24000, parsed.sampleRate());
            assertArrayEquals(seg.pcm(), parsed.pcm());

            asrMode = "array";
            assertEquals("数组结果", asr.transcribe(seg));
            asrMode = "jsonstr";
            assertEquals("内嵌结果", asr.transcribe(seg));
        }
    }

    @Test
    void dashScopeAsrStreamingEmitsCumulativePartialsAndFinal() {
        SpeechSegment seg = segment24000();
        try (DashScopeAsrEngine asr = new DashScopeAsrEngine(baseUrl, "sk-dash", null)) {
            List<TelaFatiEvent> events =
                    FlowCollectors.collectList(
                            asr.transcribe(FlowPublishers.fromIterable(List.of(seg))),
                            Duration.ofSeconds(10));
            List<String> partials =
                    events.stream()
                            .filter(e -> e instanceof TranscriptEvent t && t.isPartial())
                            .map(e -> ((TranscriptEvent) e).text())
                            .toList();
            List<String> finals =
                    events.stream()
                            .filter(e -> e instanceof TranscriptEvent t && !t.isPartial())
                            .map(e -> ((TranscriptEvent) e).text())
                            .toList();
            assertEquals(List.of("今天", "今天天气"), partials);
            assertEquals(List.of("今天天气"), finals);
            assertEquals(Boolean.TRUE, lastJson.get("stream"));
        }
    }

    /** 用 ISO-8859-1 单字节无损映射拆分 multipart，确保二进制 PCM 不被字符串编码破坏。 */
    static Map<String, Object> parseMultipart(String contentType, byte[] body) {
        String boundary = contentType.substring(contentType.indexOf("boundary=") + 9).strip();
        String raw = new String(body, StandardCharsets.ISO_8859_1);
        String delimiter = "--" + boundary;
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String part : raw.split(Pattern.quote(delimiter))) {
            int headerEnd = part.indexOf("\r\n\r\n");
            if (headerEnd < 0) continue;
            String head = part.substring(0, headerEnd);
            String content = part.substring(headerEnd + 4);
            if (content.endsWith("\r\n")) content = content.substring(0, content.length() - 2);
            int nameIdx = head.indexOf("name=\"");
            if (nameIdx < 0) continue;
            int nameEnd = head.indexOf('"', nameIdx + 6);
            String name = head.substring(nameIdx + 6, nameEnd);
            fields.put(name, content.getBytes(StandardCharsets.ISO_8859_1));
        }
        return fields;
    }
}
