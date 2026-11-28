package io.github.lincanyitse.telafati.local;

import java.net.http.HttpClient;

/**
 * Ollama 流式 LLM：OpenAI 兼容端点的本地特例（无需 API Key）。
 *
 * @see OpenAiLlmEngine
 */
public final class OllamaLlmEngine extends OpenAiLlmEngine {

    /**
     * @param baseUrl Ollama 服务地址，如 {@code http://localhost:11434}
     * @param model   模型名，如 {@code qwen2.5:7b}
     */
    public OllamaLlmEngine(String baseUrl, String model) {
        super(baseUrl, null, model);
    }

    public OllamaLlmEngine(String baseUrl, String model, HttpClient httpClient) {
        super(baseUrl, null, model, httpClient);
    }

    @Override
    public String name() {
        return "ollama-llm";
    }
}
