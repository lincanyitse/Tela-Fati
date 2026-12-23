package io.github.lincanyitse.telafati.config;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProviderSpecTest {

    @Test
    void normalizesDashesUnderscoresDotsAndCase() {
        ProviderSpec spec =
                new ProviderSpec(
                        "demo",
                        Map.of(
                                "base-url", "https://a.example",
                                "max_tokens", "1024",
                                "Sample.Rate", 16000,
                                "enable_thinking", "false"));

        assertEquals("https://a.example", spec.getString("baseUrl", null));
        assertEquals("https://a.example", spec.getString("BASE_URL", null));
        assertEquals(1024, spec.getInt("max-tokens", 0));
        assertEquals(16000, spec.getInt("sample_rate", 0));
        assertFalse(spec.getBoolean("enableThinking", true));
        assertEquals("demo", spec.name());
        assertTrue(spec.has("sampleRate"));
        assertFalse(spec.has("missing"));
    }

    @Test
    void laterKeyWinsOnNormalizedCollisionAndDefaultsAreReturned() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("base-url", "first");
        raw.put("baseUrl", "second");
        ProviderSpec spec = new ProviderSpec("p", raw);

        assertEquals("second", spec.getString("base_url", null));
        assertEquals(7, spec.getInt("count", 7));
        assertEquals(1.5, spec.getDouble("ratio", 1.5));
        assertTrue(spec.getBoolean("flag", true));
        assertEquals("bad", new ProviderSpec("p", Map.of("n", "bad")).getString("n", "x"));
        assertEquals(3, new ProviderSpec("p", Map.of("n", "bad")).getInt("n", 3));
    }

    @Test
    void getMapReturnsMutableCopyAndRequireStringValidates() {
        ProviderSpec spec =
                new ProviderSpec(
                        "ali",
                        Map.of(
                                "extra-body",
                                Map.of("enable_thinking", false),
                                "voice",
                                " Cherry "));

        Map<String, Object> extra = spec.getMap("extraBody");
        extra.put("k", "v");
        assertFalse(spec.getMap("extra-body").containsKey("k"));
        assertTrue(spec.getMap("nonexistent").isEmpty());
        assertEquals("Cherry", spec.requireString("voice", "音色"));

        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> spec.requireString("api-key", "API Key"));
        assertTrue(ex.getMessage().contains("tela.fati.providers.ali.api-key"));
        assertThrows(UnsupportedOperationException.class, () -> spec.raw().put("x", 1));
    }

    @Test
    void findKeyPrefersExactThenCaseInsensitive() {
        Map<String, Map<String, Object>> providers = new LinkedHashMap<>();
        providers.put("Qwen-TTS", Map.of("v", 1));
        providers.put("qwen-tts", Map.of("v", 2));

        assertEquals("Qwen-TTS", ProviderSpec.findKey(providers, "Qwen-TTS"));
        assertEquals("qwen-tts", ProviderSpec.findKey(providers, "qwen-tts"));
        assertEquals("Qwen-TTS", ProviderSpec.findKey(providers, "qwen-TTS"));
        assertEquals(Map.of("v", 1), ProviderSpec.findEntry(providers, "QWEN-TTS"));
        assertNull(ProviderSpec.findKey(providers, "missing"));
        assertNull(ProviderSpec.findKey(null, "x"));
    }
}
