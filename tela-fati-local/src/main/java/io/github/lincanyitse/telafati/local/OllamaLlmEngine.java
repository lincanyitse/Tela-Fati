package io.github.lincanyitse.telafati.local;

import java.net.http.HttpClient;

/**
 * Ollama 流式 LLM：OpenAI 兼容端点的本地特例（默认无需 API Key）。 baseUrl 支持 {@code http://localhost:11434} 或带 {@code
 * /v1} 的写法。
 */
public final class OllamaLlmEngine extends OpenAiLlmEngine {

    /** Ollama 本地服务默认根地址。 */
    public static final String DEFAULT_BASE_URL = "http://localhost:11434";

    /** 默认本地模型名。 */
    public static final String DEFAULT_MODEL = "qwen2.5:7b";

    /**
     * 创建 Ollama 流式 LLM 客户端（本地服务，无需 API Key）。
     *
     * @param baseUrl 服务根地址（如 {@code "http://localhost:11434"}，可带或不带 {@code /v1}）
     * @param model 模型名（如 {@code "qwen2.5:7b"}）
     */
    public OllamaLlmEngine(String baseUrl, String model) {
        super(baseUrl, null, model);
    }

    /**
     * 创建 Ollama 流式 LLM 客户端（自定义 HttpClient）。
     *
     * @param baseUrl 服务根地址
     * @param model 模型名
     * @param httpClient 自定义 HTTP 客户端
     */
    public OllamaLlmEngine(String baseUrl, String model, HttpClient httpClient) {
        super(baseUrl, null, model, httpClient);
    }

    @Override
    public String name() {
        return "ollama-llm";
    }
}
