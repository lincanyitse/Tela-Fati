package io.github.lincanyitse.telafati.llm;

import io.github.lincanyitse.telafati.engine.TelaEngine;

import java.util.Map;

/**
 * 大语言模型对话（非流式）：一次返回完整回复。
 */
public interface LlmEngine extends TelaEngine {

    /**
     * 生成回复。options 为引擎相关参数（如 temperature、model），可为空 Map。
     */
    String chat(String prompt, Map<String, Object> options);
}
