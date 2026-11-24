package io.github.lincanyitse.telafati.engine;

/**
 * 引擎基础接口：VAD / ASR / LLM / TTS 各能力模块的顶层 SPI，
 * 统一生命周期与命名，实现方保证线程安全或在文档中说明约束。
 */
public interface TelaEngine extends AutoCloseable {

    /**
     * 引擎名称，如 "sherpa-onnx-vad"、"ollama-llm"。
     */
    String name();

    /**
     * 引擎是否已初始化并可用。
     */
    boolean isRunning();

    @Override
    void close();
}
