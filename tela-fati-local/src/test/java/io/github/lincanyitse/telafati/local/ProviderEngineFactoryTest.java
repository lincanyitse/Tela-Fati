package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.config.ProviderSpec;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.rag.EmbeddingEngine;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class ProviderEngineFactoryTest {

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void factoryCreatesExpectedEngineTypesForProtocolsAndPresets() {
        assertInstanceOf(
                OpenAiLlmEngine.class,
                ProviderEngineFactory.createLlm(
                        new ProviderSpec("ds", mapOf("type", "deepseek", "api-key", "k"))));
        assertInstanceOf(
                OpenAiLlmEngine.class,
                ProviderEngineFactory.createLlm(
                        new ProviderSpec("q", mapOf("preset", "qwen", "api-key", "k"))));
        assertInstanceOf(
                AnthropicLlmEngine.class,
                ProviderEngineFactory.createLlm(
                        new ProviderSpec("claude", mapOf("type", "claude", "api-key", "k"))));

        assertInstanceOf(
                OpenAiAsrEngine.class,
                ProviderEngineFactory.createAsr(
                        new ProviderSpec("g", mapOf("type", "groq-asr", "api-key", "k"))));
        assertInstanceOf(
                DashScopeAsrEngine.class,
                ProviderEngineFactory.createAsr(
                        new ProviderSpec("d", mapOf("type", "dashscope-asr", "api-key", "k"))));
        assertInstanceOf(
                QwenRealtimeAsrEngine.class,
                ProviderEngineFactory.createAsr(
                        new ProviderSpec(
                                "qr", mapOf("type", "qwen-asr-realtime", "api-key", "k"))));
        assertInstanceOf(
                ParaformerWsAsrEngine.class,
                ProviderEngineFactory.createAsr(
                        new ProviderSpec(
                                "pf", mapOf("type", "paraformer-ws-asr", "api-key", "k"))));

        assertInstanceOf(
                OpenAiTtsEngine.class,
                ProviderEngineFactory.createTts(
                        new ProviderSpec("ot", mapOf("type", "openai-tts", "api-key", "k"))));
        assertInstanceOf(
                DashScopeTtsEngine.class,
                ProviderEngineFactory.createTts(
                        new ProviderSpec("dt", mapOf("type", "dashscope-tts", "api-key", "k"))));
        assertInstanceOf(
                QwenRealtimeTtsEngine.class,
                ProviderEngineFactory.createTts(
                        new ProviderSpec(
                                "qt", mapOf("type", "qwen-tts-realtime", "api-key", "k"))));
        assertInstanceOf(
                CosyVoiceWsTtsEngine.class,
                ProviderEngineFactory.createTts(
                        new ProviderSpec("cw", mapOf("type", "cosyvoice-ws-tts", "api-key", "k"))));
        assertInstanceOf(
                VolcengineTtsEngine.class,
                ProviderEngineFactory.createTts(
                        new ProviderSpec("vt", mapOf("type", "volcengine-tts", "api-key", "k"))));
    }

    @Test
    void qwenPresetInjectsEnableThinkingFalseButUserCanOverrideAndRemove() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/compatible-mode/v1/chat/completions",
                ex -> {
                    captured.set(
                            new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    byte[] body =
                            "data: {\"choices\":[{\"delta\":{\"content\":\"好\"}}]}\n\ndata: [DONE]\n\n"
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                    ex.sendResponseHeaders(200, 0);
                    try (OutputStream out = ex.getResponseBody()) {
                        out.write(body);
                    }
                    ex.close();
                });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/compatible-mode/v1";
        try {
            Map<String, Object> specMap =
                    mapOf("type", "qwen", "base-url", base, "api-key", "sk-local");
            try (StreamingLlmEngine llm =
                    ProviderEngineFactory.createLlm(new ProviderSpec("my-qwen", specMap))) {
                assertEquals("好", llm.chat("hi", Map.of()));
                assertEquals(
                        Boolean.FALSE, Json.parseObject(captured.get()).get("enable_thinking"));
            }

            Map<String, Object> overrideSpec =
                    mapOf(
                            "type",
                            "qwen",
                            "base-url",
                            base,
                            "api-key",
                            "sk-local",
                            "extra-body",
                            mapOf("enable_thinking", true));
            try (StreamingLlmEngine llm =
                    ProviderEngineFactory.createLlm(new ProviderSpec("my-qwen", overrideSpec))) {
                llm.chat("hi", Map.of());
                assertEquals(Boolean.TRUE, Json.parseObject(captured.get()).get("enable_thinking"));
            }

            Map<String, Object> removeSpec =
                    mapOf(
                            "type",
                            "qwen",
                            "base-url",
                            base,
                            "api-key",
                            "sk-local",
                            "extra-body",
                            mapOf("enable_thinking", null));
            try (StreamingLlmEngine llm =
                    ProviderEngineFactory.createLlm(new ProviderSpec("my-qwen", removeSpec))) {
                llm.chat("hi", Map.of());
                assertFalse(
                        Json.parseObject(captured.get()).containsKey("enable_thinking"),
                        "extra-body 设为 null 应移除预设默认参数");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void validationMessagesIncludeChineseGuidanceAndNeverEchoSecrets() {
        IllegalArgumentException missingKey =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ProviderEngineFactory.createLlm(
                                        new ProviderSpec("my-ds", mapOf("type", "deepseek"))));
        assertTrue(missingKey.getMessage().contains("tela.fati.providers.my-ds.api-key"));

        IllegalArgumentException unknownType =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ProviderEngineFactory.createAsr(
                                        new ProviderSpec("bad", mapOf("type", "not-a-provider"))));
        assertTrue(unknownType.getMessage().contains("dashscope-realtime-asr"));
        assertTrue(unknownType.getMessage().contains("openai-asr"));

        IllegalArgumentException arkModel =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ProviderEngineFactory.createLlm(
                                        new ProviderSpec(
                                                "ark",
                                                mapOf("type", "volcengine-ark", "api-key", "k"))));
        assertTrue(arkModel.getMessage().contains("接入点"));

        IllegalArgumentException sfVoice =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ProviderEngineFactory.createTts(
                                        new ProviderSpec(
                                                "sf",
                                                mapOf("type", "siliconflow-tts", "api-key", "k"))));
        assertTrue(sfVoice.getMessage().contains("voice"));

        IllegalArgumentException volcCred =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ProviderEngineFactory.createTts(
                                        new ProviderSpec("vc", mapOf("type", "volc-tts"))));
        assertTrue(volcCred.getMessage().contains("app-id"));

        IllegalArgumentException missingType =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ProviderEngineFactory.createTts(
                                        new ProviderSpec("notype", Map.of("api-key", "k"))));
        assertTrue(missingType.getMessage().contains("type"));
    }

    @Test
    void strictKeysRejectsTyposWhileDefaultWarnsOnly() {
        Map<String, Object> typoSpec =
                mapOf(
                        "type",
                        "deepseek",
                        "api-key",
                        "k",
                        "base-urrl",
                        "http://typo",
                        "strict-keys",
                        true);
        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> ProviderEngineFactory.createLlm(new ProviderSpec("typo", typoSpec)));
        assertTrue(ex.getMessage().contains("base-urrl"));

        Map<String, Object> lenient = new LinkedHashMap<>(typoSpec);
        lenient.remove("strict-keys");
        try (StreamingLlmEngine llm =
                ProviderEngineFactory.createLlm(new ProviderSpec("lenient", lenient))) {
            assertInstanceOf(OpenAiLlmEngine.class, llm);
            assertTrue(llm.isRunning());
        }

        assertFalse(ProviderEngineFactory.llmTypes().isEmpty());
        assertFalse(ProviderEngineFactory.asrTypes().isEmpty());
        assertFalse(ProviderEngineFactory.ttsTypes().isEmpty());
    }

    @Test
    void punctuatingAsrDecoratesResultsAndClosesOnce() {
        AtomicInteger restorerCalls = new AtomicInteger();
        AtomicInteger cancellableCalls = new AtomicInteger();
        AtomicBoolean delegateClosed = new AtomicBoolean();
        AtomicBoolean restorerClosed = new AtomicBoolean();

        AsrEngine rawDelegate =
                new AsrEngine() {
                    @Override
                    public String transcribe(SpeechSegment segment) {
                        return segment.startMs() < 0 ? "   " : "今天天气很好";
                    }

                    @Override
                    public String transcribe(
                            SpeechSegment segment, Duration timeout, BooleanSupplier cancelled) {
                        cancellableCalls.incrementAndGet();
                        return transcribe(segment);
                    }

                    @Override
                    public String name() {
                        return "stub";
                    }

                    @Override
                    public boolean isRunning() {
                        return !delegateClosed.get();
                    }

                    @Override
                    public void close() {
                        delegateClosed.set(true);
                    }
                };

        PunctuationRestorer restorer =
                new PunctuationRestorer() {
                    @Override
                    public String addPunctuation(String text) {
                        restorerCalls.incrementAndGet();
                        return text + "。";
                    }

                    @Override
                    public void close() {
                        restorerClosed.set(true);
                    }
                };

        PunctuatingAsrEngine decorated = new PunctuatingAsrEngine(rawDelegate, restorer);
        SpeechSegment seg = new SpeechSegment(new byte[320], 16000, 0, 10);
        assertEquals("今天天气很好。", decorated.transcribe(seg));

        SpeechSegment blank = new SpeechSegment(new byte[320], 16000, -1, 0);
        assertEquals("", decorated.transcribe(blank));
        assertEquals(1, restorerCalls.get(), "空白识别结果不应调用标点恢复模型");

        assertEquals("今天天气很好。", decorated.transcribe(seg, Duration.ofMillis(50), () -> false));
        assertEquals(1, cancellableCalls.get(), "3 参可取消重载应转发给 delegate 而非回退旧方法");

        PunctuatingAsrEngine fallback = new PunctuatingAsrEngine(rawDelegate, t -> "  ");
        assertEquals("今天天气很好", fallback.transcribe(seg), "补标点结果异常为空时回退原始文本");

        decorated.close();
        decorated.close();
        assertTrue(delegateClosed.get());
        assertTrue(restorerClosed.get());
        assertFalse(decorated.isRunning());
    }

    @Test
    void embeddingFactorySupportsProtocolsAndCloudPresetsWithTypeList() {
        List<String> types = ProviderEngineFactory.embeddingTypes();
        for (String t :
                List.of(
                        "openai-embedding",
                        "ollama-embedding",
                        "ollama-embed",
                        "dashscope-embedding",
                        "qwen-embedding",
                        "aliyun-embedding",
                        "volcengine-embedding",
                        "ark-embedding",
                        "doubao-embedding",
                        "hunyuan-embedding",
                        "tencent-embedding")) {
            assertTrue(types.contains(t), "embeddingTypes 应包含 " + t);
        }

        try (EmbeddingEngine e =
                ProviderEngineFactory.createEmbedding(
                        new ProviderSpec(
                                "oe",
                                mapOf(
                                        "type",
                                        "openai-embedding",
                                        "api-key",
                                        "k",
                                        "dimensions",
                                        128)))) {
            assertInstanceOf(OpenAiEmbeddingEngine.class, e);
            assertEquals(128, e.dimensions());
        }
        try (EmbeddingEngine e =
                ProviderEngineFactory.createEmbedding(
                        new ProviderSpec("ol", mapOf("type", "ollama-embed", "model", "bge-m3")))) {
            assertInstanceOf(OllamaEmbeddingEngine.class, e);
            assertEquals(-1, e.dimensions());
        }
        try (EmbeddingEngine e =
                ProviderEngineFactory.createEmbedding(
                        new ProviderSpec("ds", mapOf("type", "qwen-embedding", "api-key", "k")))) {
            assertInstanceOf(OpenAiEmbeddingEngine.class, e);
        }
        try (EmbeddingEngine e =
                ProviderEngineFactory.createEmbedding(
                        new ProviderSpec(
                                "ark",
                                mapOf(
                                        "type",
                                        "ark-embedding",
                                        "api-key",
                                        "k",
                                        "model",
                                        "doubao-embedding-large-text-240915")))) {
            assertInstanceOf(OpenAiEmbeddingEngine.class, e);
        }
        try (EmbeddingEngine e =
                ProviderEngineFactory.createEmbedding(
                        new ProviderSpec(
                                "hy", mapOf("type", "tencent-embedding", "api-key", "k")))) {
            assertInstanceOf(OpenAiEmbeddingEngine.class, e);
        }
    }

    @Test
    void embeddingFactoryValidationIsChineseAndNeverLeaksKey() {
        IllegalArgumentException missingKey =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ProviderEngineFactory.createEmbedding(
                                        new ProviderSpec(
                                                "my-emb", mapOf("type", "dashscope-embedding"))));
        assertTrue(missingKey.getMessage().contains("tela.fati.providers.my-emb.api-key"));
        assertFalse(missingKey.getMessage().contains("sk-secret-value"));

        IllegalArgumentException volcModel =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ProviderEngineFactory.createEmbedding(
                                        new ProviderSpec(
                                                "ark",
                                                mapOf(
                                                        "type",
                                                        "volcengine-embedding",
                                                        "api-key",
                                                        "sk-secret-value"))));
        assertTrue(volcModel.getMessage().contains("model"));
        assertFalse(volcModel.getMessage().contains("sk-secret-value"));

        IllegalArgumentException unknown =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ProviderEngineFactory.createEmbedding(
                                        new ProviderSpec("bad", mapOf("type", "nope"))));
        assertTrue(unknown.getMessage().contains("openai-embedding"));
        assertTrue(unknown.getMessage().contains("ollama-embedding"));

        IllegalArgumentException strictTypo =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                ProviderEngineFactory.createEmbedding(
                                        new ProviderSpec(
                                                "t",
                                                mapOf(
                                                        "type",
                                                        "openai-embedding",
                                                        "api-key",
                                                        "sk-secret-value",
                                                        "dimensionz",
                                                        128,
                                                        "strict-keys",
                                                        true))));
        assertTrue(strictTypo.getMessage().contains("dimensionz"));
        assertFalse(strictTypo.getMessage().contains("sk-secret-value"));
    }
}
