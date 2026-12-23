package io.github.lincanyitse.telafati.llm;

import io.github.lincanyitse.telafati.engine.TelaEngine;
import java.util.Map;

/** 大语言模型对话（非流式）。 */
public interface LlmEngine extends TelaEngine {

    /**
     * 非流式对话：一次性返回完整回复。
     *
     * @param prompt 用户输入文本
     * @param options 实现相关的选项（如模型、温度等）；可为 null，含义由实现定义
     * @return 完整回复文本
     */
    String chat(String prompt, Map<String, Object> options);
}
