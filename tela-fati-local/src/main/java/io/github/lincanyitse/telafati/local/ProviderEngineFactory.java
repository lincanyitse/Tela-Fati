package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.config.ProviderSpec;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.rag.EmbeddingEngine;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 供应商统一工厂：按 {@link ProviderSpec} 中的 {@code type}（或同义字段 {@code preset}）创建 LLM / ASR / TTS /
 * Embedding 引擎。
 *
 * <p>设计约定：
 *
 * <ul>
 *   <li>支持“协议类型”（如 {@code openai-llm}、{@code anthropic}、{@code openai-asr}、{@code
 *       openai-tts}）与“供应商预设别名” （如 {@code deepseek}、{@code qwen}、{@code
 *       dashscope-realtime-asr}、{@code dashscope-realtime-tts}）两种写法；用户显式配置的 {@code base-url}、{@code
 *       model} 永远优先于预设默认值。
 *   <li>启动期必填参数校验：缺 API Key、缺模型、缺音色等直接抛出中文 {@link IllegalArgumentException}，指明完整的配置路径（不含任何密钥值）。
 *   <li>松散 Map 防拼写错误：未知键名默认输出 {@code WARNING} 日志（只打印键名、绝不打印值）；配置 {@code strict-keys: true} 时直接拒绝启动。
 *   <li>纯 JDK HTTP/WebSocket + 自研 JSON 与 C 编解码封装，不引入任何厂商 SDK。
 * </ul>
 */
public final class ProviderEngineFactory {

    private static final System.Logger LOG =
            System.getLogger(ProviderEngineFactory.class.getName());

    private static final String[] COMMON_KEYS = {
        "type",
        "preset",
        "strict-keys",
        "base-url",
        "api-key",
        "timeout-seconds",
        "connect-timeout-seconds"
    };

    private static final Map<String, String> LLM_ALIASES = new LinkedHashMap<>();
    private static final Map<String, String> ASR_ALIASES = new LinkedHashMap<>();
    private static final Map<String, String> TTS_ALIASES = new LinkedHashMap<>();
    private static final Map<String, String> EMBEDDING_ALIASES = new LinkedHashMap<>();

    static {
        LLM_ALIASES.put("openai", "openai");
        LLM_ALIASES.put("openai-llm", "openai-llm");
        LLM_ALIASES.put("ollama", "ollama");
        LLM_ALIASES.put("deepseek", "deepseek");
        LLM_ALIASES.put("qwen", "qwen");
        LLM_ALIASES.put("dashscope", "qwen");
        LLM_ALIASES.put("moonshot", "moonshot");
        LLM_ALIASES.put("kimi", "moonshot");
        LLM_ALIASES.put("zhipu", "zhipu");
        LLM_ALIASES.put("glm", "zhipu");
        LLM_ALIASES.put("volcengine-ark", "volcengine-ark");
        LLM_ALIASES.put("ark", "volcengine-ark");
        LLM_ALIASES.put("siliconflow", "siliconflow");
        LLM_ALIASES.put("groq", "groq");
        LLM_ALIASES.put("gemini", "gemini");
        LLM_ALIASES.put("vllm", "vllm");
        LLM_ALIASES.put("anthropic", "anthropic");
        LLM_ALIASES.put("claude", "anthropic");

        ASR_ALIASES.put("openai-asr", "openai-asr");
        ASR_ALIASES.put("groq-asr", "groq-asr");
        ASR_ALIASES.put("siliconflow-asr", "siliconflow-asr");
        ASR_ALIASES.put("dashscope-asr", "dashscope-asr");
        ASR_ALIASES.put("qwen3-asr-flash", "dashscope-asr");
        ASR_ALIASES.put("dashscope-realtime-asr", "dashscope-realtime-asr");
        ASR_ALIASES.put("qwen-asr-realtime", "dashscope-realtime-asr");
        ASR_ALIASES.put("qwen3-asr-realtime", "dashscope-realtime-asr");
        ASR_ALIASES.put("dashscope-ws-asr", "dashscope-ws-asr");
        ASR_ALIASES.put("paraformer-ws-asr", "dashscope-ws-asr");

        TTS_ALIASES.put("openai-tts", "openai-tts");
        TTS_ALIASES.put("siliconflow-tts", "siliconflow-tts");
        TTS_ALIASES.put("dashscope-tts", "dashscope-tts");
        TTS_ALIASES.put("dashscope-http-tts", "dashscope-tts");
        TTS_ALIASES.put("dashscope-realtime-tts", "dashscope-realtime-tts");
        TTS_ALIASES.put("qwen-tts-realtime", "dashscope-realtime-tts");
        TTS_ALIASES.put("qwen3-tts-realtime", "dashscope-realtime-tts");
        TTS_ALIASES.put("dashscope-ws-tts", "dashscope-ws-tts");
        TTS_ALIASES.put("cosyvoice-ws-tts", "dashscope-ws-tts");
        TTS_ALIASES.put("volcengine-tts", "volcengine-tts");
        TTS_ALIASES.put("volc-tts", "volcengine-tts");
        TTS_ALIASES.put("doubao-tts", "volcengine-tts");

        EMBEDDING_ALIASES.put("openai-embedding", "openai-embedding");
        EMBEDDING_ALIASES.put("ollama-embedding", "ollama-embedding");
        EMBEDDING_ALIASES.put("ollama-embed", "ollama-embedding");
        EMBEDDING_ALIASES.put("dashscope-embedding", "dashscope-embedding");
        EMBEDDING_ALIASES.put("qwen-embedding", "dashscope-embedding");
        EMBEDDING_ALIASES.put("aliyun-embedding", "dashscope-embedding");
        EMBEDDING_ALIASES.put("volcengine-embedding", "volcengine-embedding");
        EMBEDDING_ALIASES.put("ark-embedding", "volcengine-embedding");
        EMBEDDING_ALIASES.put("doubao-embedding", "volcengine-embedding");
        EMBEDDING_ALIASES.put("hunyuan-embedding", "hunyuan-embedding");
        EMBEDDING_ALIASES.put("tencent-embedding", "hunyuan-embedding");
    }

    private ProviderEngineFactory() {}

    /**
     * 返回全部支持的 LLM type/别名列表（排序后不可变）。
     *
     * @return 支持的 type 名集合
     */
    public static List<String> llmTypes() {
        return Collections.unmodifiableList(new ArrayList<>(new TreeSet<>(LLM_ALIASES.keySet())));
    }

    /**
     * 返回全部支持的 ASR type/别名列表（排序后不可变）。
     *
     * @return 支持的 type 名集合
     */
    public static List<String> asrTypes() {
        return Collections.unmodifiableList(new ArrayList<>(new TreeSet<>(ASR_ALIASES.keySet())));
    }

    /**
     * 返回全部支持的 TTS type/别名列表（排序后不可变）。
     *
     * @return 支持的 type 名集合
     */
    public static List<String> ttsTypes() {
        return Collections.unmodifiableList(new ArrayList<>(new TreeSet<>(TTS_ALIASES.keySet())));
    }

    /**
     * 返回全部支持的 Embedding type/别名列表（排序后不可变）。
     *
     * @return 支持的 type 名集合
     */
    public static List<String> embeddingTypes() {
        return Collections.unmodifiableList(
                new ArrayList<>(new TreeSet<>(EMBEDDING_ALIASES.keySet())));
    }

    /**
     * 创建 LLM 流式引擎。支持 OpenAI
     * 兼容生态预设（OpenAI/DeepSeek/Qwen/Moonshot/GLM/火山方舟/SiliconFlow/Groq/Gemini/Ollama/vLLM） 与
     * Anthropic Claude 原生协议（{@code anthropic}/{@code claude}）。
     *
     * @param spec 供应商参数视图
     * @return 流式 LLM 引擎实例
     */
    public static StreamingLlmEngine createLlm(ProviderSpec spec) {
        String rawType = resolveType(spec, llmTypes());
        String kind = LLM_ALIASES.get(rawType);
        if (kind == null) throw unknownType(spec, rawType, "LLM", llmTypes());

        Set<String> allowed =
                normKeys(COMMON_KEYS, "model", "max-tokens", "temperature", "extra-body");
        if (!kind.equals("anthropic")) {
            allowed.add(ProviderSpec.normalizeKey("include-reasoning"));
        }
        checkUnknownKeys(spec, allowed);

        Duration timeout = Duration.ofSeconds(spec.getLong("timeout-seconds", 600));
        HttpClient httpClient = httpClientFor(spec);

        if ("anthropic".equals(kind)) {
            String baseUrl = spec.getString("base-url", AnthropicLlmEngine.DEFAULT_BASE_URL);
            String model = spec.getString("model", AnthropicLlmEngine.DEFAULT_MODEL);
            String apiKey = requireApiKey(spec);
            int maxTokens = spec.getInt("max-tokens", 4096);
            Map<String, Object> extra = buildLlmExtraBody(spec, null);
            return new AnthropicLlmEngine(
                    baseUrl, apiKey, model, httpClient, maxTokens, extra, timeout);
        }

        String baseUrl;
        String model;
        String apiKey = spec.getString("api-key");
        Map<String, Object> presetExtra = new LinkedHashMap<>();
        switch (kind) {
            case "openai" -> {
                baseUrl = spec.getString("base-url", OpenAiLlmEngine.DEFAULT_BASE_URL);
                model = spec.getString("model", OpenAiLlmEngine.DEFAULT_MODEL);
                requireApiKey(spec);
            }
            case "openai-llm" -> {
                baseUrl =
                        requireText(
                                spec.getString("base-url"),
                                "base-url",
                                spec.name(),
                                "OpenAI 兼容类型 openai-llm 必须显式配置 base-url");
                model = spec.requireString("model", "模型名");
            }
            case "ollama" -> {
                baseUrl = spec.getString("base-url", OllamaLlmEngine.DEFAULT_BASE_URL);
                model = spec.getString("model", OllamaLlmEngine.DEFAULT_MODEL);
            }
            case "vllm" -> {
                baseUrl = spec.getString("base-url", "http://localhost:8000/v1");
                model = spec.requireString("model", "模型名（vLLM 服务加载的模型 ID）");
            }
            case "deepseek" -> {
                baseUrl = spec.getString("base-url", "https://api.deepseek.com");
                model = spec.getString("model", "deepseek-chat");
                apiKey = requireApiKey(spec);
            }
            case "qwen" -> {
                baseUrl =
                        spec.getString(
                                "base-url", "https://dashscope.aliyuncs.com/compatible-mode/v1");
                model = spec.getString("model", "qwen-flash");
                presetExtra.put("enable_thinking", false);
                apiKey = requireApiKey(spec);
            }
            case "moonshot" -> {
                baseUrl = spec.getString("base-url", "https://api.moonshot.cn/v1");
                model = spec.getString("model", "moonshot-v1-8k");
                apiKey = requireApiKey(spec);
            }
            case "zhipu" -> {
                baseUrl = spec.getString("base-url", "https://open.bigmodel.cn/api/paas/v4");
                model = spec.getString("model", "glm-4-flash");
                presetExtra.put("thinking", Map.of("type", "disabled"));
                apiKey = requireApiKey(spec);
            }
            case "volcengine-ark" -> {
                baseUrl = spec.getString("base-url", "https://ark.cn-beijing.volces.com/api/v3");
                model =
                        requireText(
                                spec.getString("model"),
                                "model",
                                spec.name(),
                                "火山方舟（volcengine-ark）推理接入点 ID（ep-...）或模型 ID");
                apiKey = requireApiKey(spec);
            }
            case "siliconflow" -> {
                baseUrl = spec.getString("base-url", "https://api.siliconflow.cn/v1");
                model = spec.getString("model", "Qwen/Qwen2.5-7B-Instruct");
                apiKey = requireApiKey(spec);
            }
            case "groq" -> {
                baseUrl = spec.getString("base-url", "https://api.groq.com/openai/v1");
                model = spec.getString("model", "llama-3.1-8b-instant");
                apiKey = requireApiKey(spec);
            }
            case "gemini" -> {
                baseUrl =
                        spec.getString(
                                "base-url",
                                "https://generativelanguage.googleapis.com/v1beta/openai");
                model = spec.getString("model", "gemini-2.5-flash");
                apiKey = requireApiKey(spec);
            }
            default -> throw unknownType(spec, rawType, "LLM", llmTypes());
        }

        Map<String, Object> extra = buildLlmExtraBody(spec, presetExtra);
        return new OpenAiLlmEngine(
                baseUrl,
                apiKey,
                model,
                httpClient,
                extra,
                spec.getBoolean("include-reasoning", false),
                timeout);
    }

    private static Map<String, Object> buildLlmExtraBody(
            ProviderSpec spec, Map<String, Object> presetExtra) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (presetExtra != null) merged.putAll(presetExtra);
        StreamingHttpSupport.mergeProtected(merged, spec.getMap("extra-body"));
        if (spec.has("temperature")) {
            merged.put("temperature", spec.getDouble("temperature", 0.7));
        }
        return merged;
    }

    /**
     * 创建 ASR 引擎。支持 OpenAI 兼容 multipart 转写、阿里云百炼 qwen3-asr-flash（HTTP OpenAI 兼容）、 千问实时 ASR
     * WebSocket（{@code dashscope-realtime-asr}）与 Paraformer 双工 WebSocket ASR（{@code
     * dashscope-ws-asr}）。
     *
     * @param spec 供应商参数视图
     * @return ASR 引擎实例（部分类型同时实现 {@code StreamingAsrEngine}）
     */
    public static AsrEngine createAsr(ProviderSpec spec) {
        String rawType = resolveType(spec, asrTypes());
        String kind = ASR_ALIASES.get(rawType);
        if (kind == null) throw unknownType(spec, rawType, "ASR", asrTypes());

        switch (kind) {
            case "openai-asr", "groq-asr", "siliconflow-asr" -> {
                checkUnknownKeys(spec, normKeys(COMMON_KEYS, "model", "language", "prompt"));
                String defaultBase;
                String defaultModel;
                boolean requireKey;
                switch (kind) {
                    case "groq-asr" -> {
                        defaultBase = "https://api.groq.com/openai/v1";
                        defaultModel = "whisper-large-v3-turbo";
                        requireKey = true;
                    }
                    case "siliconflow-asr" -> {
                        defaultBase = "https://api.siliconflow.cn/v1";
                        defaultModel = "FunAudioLLM/SenseVoiceSmall";
                        requireKey = true;
                    }
                    default -> {
                        defaultBase = OpenAiAsrEngine.DEFAULT_BASE_URL;
                        defaultModel = OpenAiAsrEngine.DEFAULT_MODEL;
                        requireKey = false;
                    }
                }
                String baseUrl = spec.getString("base-url", defaultBase);
                String apiKey = requireKey ? requireApiKey(spec) : spec.getString("api-key");
                String model = spec.getString("model", defaultModel);
                return new OpenAiAsrEngine(
                        baseUrl,
                        apiKey,
                        model,
                        spec.getString("language"),
                        spec.getString("prompt"),
                        httpClientFor(spec),
                        Duration.ofSeconds(spec.getLong("timeout-seconds", 120)));
            }
            case "dashscope-asr" -> {
                checkUnknownKeys(
                        spec,
                        normKeys(COMMON_KEYS, "model", "language", "enable-itn", "extra-body"));
                String baseUrl = spec.getString("base-url", DashScopeAsrEngine.DEFAULT_BASE_URL);
                String apiKey = requireApiKey(spec);
                String model = spec.getString("model", DashScopeAsrEngine.DEFAULT_MODEL);
                return new DashScopeAsrEngine(
                        baseUrl,
                        apiKey,
                        model,
                        spec.getString("language"),
                        spec.getBoolean("enable-itn", true),
                        spec.getMap("extra-body"),
                        httpClientFor(spec),
                        Duration.ofSeconds(spec.getLong("timeout-seconds", 120)));
            }
            case "dashscope-realtime-asr" -> {
                checkUnknownKeys(
                        spec,
                        normKeys(
                                COMMON_KEYS,
                                "model",
                                "sample-rate",
                                "language",
                                "corpus",
                                "mode",
                                "vad-threshold",
                                "silence-duration-ms",
                                "workspace-id",
                                "extra-session",
                                "extra-body",
                                "connect-timeout-seconds"));
                Map<String, Object> extraSession = spec.getMap("extra-body");
                extraSession.putAll(spec.getMap("extra-session"));
                return new QwenRealtimeAsrEngine(
                        spec.getString("base-url"),
                        requireApiKey(spec),
                        spec.getString("model", QwenRealtimeAsrEngine.DEFAULT_MODEL),
                        spec.getInt("sample-rate", 16000),
                        spec.getString("language"),
                        spec.getString("corpus"),
                        spec.getString("mode", "manual"),
                        spec.getDouble("vad-threshold", 0.2),
                        spec.getInt("silence-duration-ms", 800),
                        spec.getString("workspace-id"),
                        extraSession,
                        StreamingHttpSupport.newHttpClient(
                                Duration.ofSeconds(spec.getLong("connect-timeout-seconds", 10))),
                        spec.getLong("connect-timeout-seconds", 10),
                        spec.getLong("timeout-seconds", 120));
            }
            case "dashscope-ws-asr" -> {
                checkUnknownKeys(
                        spec,
                        normKeys(
                                COMMON_KEYS,
                                "model",
                                "sample-rate",
                                "language",
                                "realtime-pacing",
                                "extra-parameters",
                                "workspace-id",
                                "connect-timeout-seconds"));
                return new ParaformerWsAsrEngine(
                        spec.getString("base-url"),
                        requireApiKey(spec),
                        spec.getString("model", ParaformerWsAsrEngine.DEFAULT_MODEL),
                        spec.getInt("sample-rate", 16000),
                        spec.getString("language"),
                        spec.getBoolean("realtime-pacing", false),
                        spec.getMap("extra-parameters"),
                        spec.getString("workspace-id"),
                        StreamingHttpSupport.newHttpClient(
                                Duration.ofSeconds(spec.getLong("connect-timeout-seconds", 15))),
                        spec.getLong("connect-timeout-seconds", 15),
                        spec.getLong("timeout-seconds", 120));
            }
            default -> throw unknownType(spec, rawType, "ASR", asrTypes());
        }
    }

    /**
     * 创建 TTS 流式引擎。支持 OpenAI 兼容 {@code /audio/speech}、阿里云百炼 HTTP SSE TTS、千问实时 TTS WebSocket（{@code
     * dashscope-realtime-tts}）、CosyVoice 双工 WebSocket TTS（{@code dashscope-ws-tts}）以及火山豆包 V3 HTTP
     * SSE TTS。
     *
     * @param spec 供应商参数视图
     * @return 流式 TTS 引擎实例
     */
    public static StreamingTtsEngine createTts(ProviderSpec spec) {
        String rawType = resolveType(spec, ttsTypes());
        String kind = TTS_ALIASES.get(rawType);
        if (kind == null) throw unknownType(spec, rawType, "TTS", ttsTypes());

        switch (kind) {
            case "openai-tts" -> {
                checkUnknownKeys(
                        spec,
                        normKeys(
                                COMMON_KEYS,
                                "model",
                                "voice",
                                "response-format",
                                "instructions",
                                "speed",
                                "extra-body"));
                String baseUrl = spec.getString("base-url", OpenAiTtsEngine.DEFAULT_BASE_URL);
                String apiKey =
                        spec.getString("base-url") != null
                                ? spec.getString("api-key")
                                : requireApiKey(spec);
                Double speed = spec.getDoubleOrNull("speed");
                return new OpenAiTtsEngine(
                        baseUrl,
                        apiKey,
                        spec.getString("model", OpenAiTtsEngine.DEFAULT_MODEL),
                        spec.getString("voice", OpenAiTtsEngine.DEFAULT_VOICE),
                        spec.getString("response-format", "mp3"),
                        spec.getString("instructions"),
                        speed,
                        spec.getMap("extra-body"),
                        httpClientFor(spec),
                        Duration.ofSeconds(spec.getLong("timeout-seconds", 120)));
            }
            case "siliconflow-tts" -> {
                checkUnknownKeys(
                        spec,
                        normKeys(
                                COMMON_KEYS,
                                "model",
                                "voice",
                                "response-format",
                                "speed",
                                "extra-body"));
                String baseUrl = spec.getString("base-url", "https://api.siliconflow.cn/v1");
                String voice =
                        requireText(
                                spec.getString("voice"),
                                "voice",
                                spec.name(),
                                "SiliconFlow TTS 请配置完整 voice（例如 FunAudioLLM/CosyVoice2-0.5B:alex）");
                return new OpenAiTtsEngine(
                        baseUrl,
                        requireApiKey(spec),
                        spec.getString("model", "FunAudioLLM/CosyVoice2-0.5B"),
                        voice,
                        spec.getString("response-format", "mp3"),
                        null,
                        spec.getDoubleOrNull("speed"),
                        spec.getMap("extra-body"),
                        httpClientFor(spec),
                        Duration.ofSeconds(spec.getLong("timeout-seconds", 120)));
            }
            case "dashscope-tts" -> {
                checkUnknownKeys(
                        spec,
                        normKeys(
                                COMMON_KEYS,
                                "model",
                                "voice",
                                "language-type",
                                "sample-rate",
                                "endpoint-path",
                                "instructions",
                                "extra-input",
                                "extra-body"));
                String model = spec.getString("model", DashScopeTtsEngine.DEFAULT_MODEL);
                String defaultVoice =
                        model.toLowerCase(Locale.ROOT).startsWith("cosyvoice")
                                ? CosyVoiceWsTtsEngine.DEFAULT_VOICE
                                : DashScopeTtsEngine.DEFAULT_VOICE;
                return new DashScopeTtsEngine(
                        spec.getString("base-url", DashScopeTtsEngine.DEFAULT_BASE_URL),
                        requireApiKey(spec),
                        model,
                        spec.getString("voice", defaultVoice),
                        spec.getString("language-type", "Auto"),
                        spec.getInt("sample-rate", 24000),
                        spec.getString("endpoint-path"),
                        spec.getString("instructions"),
                        spec.getMap("extra-input"),
                        spec.getMap("extra-body"),
                        httpClientFor(spec),
                        Duration.ofSeconds(spec.getLong("timeout-seconds", 120)));
            }
            case "dashscope-realtime-tts" -> {
                checkUnknownKeys(
                        spec,
                        normKeys(
                                COMMON_KEYS,
                                "model",
                                "voice",
                                "mode",
                                "language-type",
                                "response-format",
                                "sample-rate",
                                "instructions",
                                "speech-rate",
                                "pitch-rate",
                                "volume",
                                "workspace-id",
                                "extra-session",
                                "extra-body",
                                "connect-timeout-seconds"));
                Map<String, Object> extraSession = spec.getMap("extra-body");
                if (spec.has("speech-rate")) {
                    extraSession.put("speech_rate", spec.getDouble("speech-rate", 1.0));
                }
                if (spec.has("pitch-rate")) {
                    extraSession.put("pitch_rate", spec.getDouble("pitch-rate", 1.0));
                }
                if (spec.has("volume")) {
                    extraSession.put("volume", spec.getInt("volume", 50));
                }
                extraSession.putAll(spec.getMap("extra-session"));
                return new QwenRealtimeTtsEngine(
                        spec.getString("base-url"),
                        requireApiKey(spec),
                        spec.getString("model", QwenRealtimeTtsEngine.DEFAULT_MODEL),
                        spec.getString("voice", QwenRealtimeTtsEngine.DEFAULT_VOICE),
                        spec.getString("mode", "commit"),
                        spec.getString("language-type", "Auto"),
                        spec.getString("response-format", "pcm"),
                        spec.getInt("sample-rate", 24000),
                        spec.getString("instructions"),
                        extraSession,
                        spec.getString("workspace-id"),
                        StreamingHttpSupport.newHttpClient(
                                Duration.ofSeconds(spec.getLong("connect-timeout-seconds", 15))),
                        spec.getLong("connect-timeout-seconds", 15),
                        spec.getLong("timeout-seconds", 120));
            }
            case "dashscope-ws-tts" -> {
                checkUnknownKeys(
                        spec,
                        normKeys(
                                COMMON_KEYS,
                                "model",
                                "voice",
                                "format",
                                "sample-rate",
                                "volume",
                                "rate",
                                "pitch",
                                "enable-ssml",
                                "extra-parameters",
                                "workspace-id",
                                "connect-timeout-seconds"));
                return new CosyVoiceWsTtsEngine(
                        spec.getString("base-url"),
                        requireApiKey(spec),
                        spec.getString("model", CosyVoiceWsTtsEngine.DEFAULT_MODEL),
                        spec.getString("voice", CosyVoiceWsTtsEngine.DEFAULT_VOICE),
                        spec.getString("format", "pcm"),
                        spec.getInt("sample-rate", 24000),
                        spec.getInt("volume", 50),
                        spec.getDouble("rate", 1.0),
                        spec.getDouble("pitch", 1.0),
                        spec.getBoolean("enable-ssml", false),
                        spec.getMap("extra-parameters"),
                        spec.getString("workspace-id"),
                        StreamingHttpSupport.newHttpClient(
                                Duration.ofSeconds(spec.getLong("connect-timeout-seconds", 15))),
                        spec.getLong("connect-timeout-seconds", 15),
                        spec.getLong("timeout-seconds", 120));
            }
            case "volcengine-tts" -> {
                checkUnknownKeys(
                        spec,
                        normKeys(
                                COMMON_KEYS,
                                "app-id",
                                "access-key",
                                "resource-id",
                                "speaker",
                                "format",
                                "sample-rate",
                                "voice-instruction",
                                "emotion",
                                "speed-ratio",
                                "req-model",
                                "extra-body"));
                String baseUrl = spec.getString("base-url", VolcengineTtsEngine.DEFAULT_ENDPOINT);
                return new VolcengineTtsEngine(
                        baseUrl,
                        spec.getString("api-key"),
                        spec.getString("app-id"),
                        spec.getString("access-key"),
                        spec.getString("resource-id", VolcengineTtsEngine.DEFAULT_RESOURCE_ID),
                        spec.getString("speaker", VolcengineTtsEngine.DEFAULT_SPEAKER),
                        spec.getString("format", "mp3"),
                        spec.getInt("sample-rate", 24000),
                        spec.getString("voice-instruction"),
                        spec.getString("emotion"),
                        spec.getDoubleOrNull("speed-ratio"),
                        spec.getString("req-model"),
                        spec.getMap("extra-body"),
                        httpClientFor(spec),
                        Duration.ofSeconds(spec.getLong("timeout-seconds", 120)));
            }
            default -> throw unknownType(spec, rawType, "TTS", ttsTypes());
        }
    }

    /**
     * 创建 Embedding 向量化引擎。支持 OpenAI 兼容 {@code /embeddings}（{@code openai-embedding}）与 Ollama 原生
     * {@code /api/embed}（{@code ollama-embedding}），以及阿里云百炼 {@code text-embedding-v3/v4}、火山方舟、腾讯混元等
     * OpenAI 兼容 {@code /embeddings} 的供应商预设别名。
     *
     * @param spec 供应商参数视图
     * @return 向量化引擎实例
     */
    public static EmbeddingEngine createEmbedding(ProviderSpec spec) {
        String rawType = resolveType(spec, embeddingTypes());
        String kind = EMBEDDING_ALIASES.get(rawType);
        if (kind == null) throw unknownType(spec, rawType, "Embedding", embeddingTypes());

        Set<String> allowed = normKeys(COMMON_KEYS, "model", "dimensions", "extra-body");
        checkUnknownKeys(spec, allowed);
        Duration timeout = Duration.ofSeconds(spec.getLong("timeout-seconds", 60));

        if ("ollama-embedding".equals(kind)) {
            String baseUrl = spec.getString("base-url", OllamaEmbeddingEngine.DEFAULT_BASE_URL);
            String model = spec.getString("model", OllamaEmbeddingEngine.DEFAULT_MODEL);
            return new OllamaEmbeddingEngine(baseUrl, model, httpClientFor(spec), timeout);
        }

        // kind 必为 EMBEDDING_ALIASES 的 OpenAI 兼容预设之一；volcengine 模型缺省为 null 表示必须显式配置
        EmbeddingPreset preset = EMBEDDING_PRESETS.get(kind);
        if (preset == null) throw unknownType(spec, rawType, "Embedding", embeddingTypes());
        String baseUrl = spec.getString("base-url", preset.defaultBaseUrl());
        String model =
                preset.defaultModel() != null
                        ? spec.getString("model", preset.defaultModel())
                        : spec.requireString(
                                "model", "模型 ID（如 doubao-embedding-large-text-240915 或接入点 ID）");
        return new OpenAiEmbeddingEngine(
                baseUrl,
                requireApiKey(spec),
                model,
                spec.getInt("dimensions", -1),
                spec.getMap("extra-body"),
                httpClientFor(spec),
                timeout);
    }

    private record EmbeddingPreset(String defaultBaseUrl, String defaultModel) {}

    private static final Map<String, EmbeddingPreset> EMBEDDING_PRESETS =
            Map.of(
                    "openai-embedding",
                    new EmbeddingPreset(
                            OpenAiEmbeddingEngine.DEFAULT_BASE_URL,
                            OpenAiEmbeddingEngine.DEFAULT_MODEL),
                    "dashscope-embedding",
                    new EmbeddingPreset(DashScopeAsrEngine.DEFAULT_BASE_URL, "text-embedding-v4"),
                    "volcengine-embedding",
                    new EmbeddingPreset("https://ark.cn-beijing.volces.com/api/v3", null),
                    "hunyuan-embedding",
                    new EmbeddingPreset(
                            "https://api.hunyuan.cloud.tencent.com/v1", "hunyuan-embedding"));

    private static String resolveType(ProviderSpec spec, List<String> supported) {
        String t = spec.getString("type", spec.getString("preset", ""));
        if (t == null || t.isBlank()) {
            throw new IllegalArgumentException(
                    "供应商 '"
                            + spec.name()
                            + "' 缺少必填 type（请设置 tela.fati.providers."
                            + spec.name()
                            + ".type；支持："
                            + String.join(", ", supported)
                            + "）");
        }
        return t.strip().toLowerCase(Locale.ROOT);
    }

    private static String requireApiKey(ProviderSpec spec) {
        String key = spec.getString("api-key");
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException(
                    "供应商 '"
                            + spec.name()
                            + "' 缺少 API 密钥，请设置 tela.fati.providers."
                            + spec.name()
                            + ".api-key（建议通过环境变量占位注入，勿硬编码到仓库）");
        }
        return key.strip();
    }

    private static String requireText(String value, String field, String specName, String hint) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    "供应商 '"
                            + specName
                            + "' 缺少必填参数 "
                            + field
                            + "："
                            + hint
                            + "（配置项 tela.fati.providers."
                            + specName
                            + "."
                            + field
                            + "）");
        }
        return value.strip();
    }

    private static IllegalArgumentException unknownType(
            ProviderSpec spec, String type, String kindLabel, List<String> supported) {
        return new IllegalArgumentException(
                "供应商 '"
                        + spec.name()
                        + "' 不支持的 "
                        + kindLabel
                        + " type='"
                        + type
                        + "'；支持列表："
                        + String.join(", ", supported));
    }

    private static Set<String> normKeys(String[] common, String... extra) {
        Set<String> set = new LinkedHashSet<>();
        for (String k : common) set.add(ProviderSpec.normalizeKey(k));
        for (String k : extra) set.add(ProviderSpec.normalizeKey(k));
        return set;
    }

    private static void checkUnknownKeys(ProviderSpec spec, Set<String> allowedNormalized) {
        List<String> unknown = new ArrayList<>();
        for (String rawKey : spec.rawKeys()) {
            if (!allowedNormalized.contains(ProviderSpec.normalizeKey(rawKey))) {
                unknown.add(rawKey);
            }
        }
        if (unknown.isEmpty()) return;
        if (spec.getBoolean("strict-keys", false)) {
            throw new IllegalArgumentException(
                    "供应商 '"
                            + spec.name()
                            + "' 配置了未知参数键 "
                            + unknown
                            + "（strict-keys=true；请检查拼写，支持的键名见 docs/providers-and-models.md）");
        }
        LOG.log(
                System.Logger.Level.WARNING,
                "供应商 '"
                        + spec.name()
                        + "' 包含未识别的配置键 "
                        + unknown
                        + "（已忽略，请检查是否拼写错误；如需启动即报错可设 strict-keys: true）");
    }

    private static HttpClient httpClientFor(ProviderSpec spec) {
        return StreamingHttpSupport.newHttpClient(
                Duration.ofSeconds(spec.getLong("connect-timeout-seconds", 10)));
    }
}
