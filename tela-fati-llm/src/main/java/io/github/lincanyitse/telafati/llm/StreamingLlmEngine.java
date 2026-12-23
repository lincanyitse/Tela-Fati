package io.github.lincanyitse.telafati.llm;

import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import java.util.Map;
import java.util.concurrent.Flow;

/**
 * 大语言模型对话（流式）：输出事件流（LLM_DELTA 增量、LLM_DONE 完成）。 默认 {@link #chat} 只聚合实现 {@link TextEvent} 的增量事件，不会因
 * LLM_DONE 重复拼接全文。
 */
public interface StreamingLlmEngine extends LlmEngine {

    /**
     * 流式对话：输出事件流（LLM_DELTA 增量文本、LLM_DONE 完成事件）。
     *
     * @param prompt 用户输入文本
     * @param options 实现相关的选项（如模型、温度等）；可为 null，含义由实现定义
     * @return 事件发布者（{@code TelaFatiEvent}）
     */
    Flow.Publisher<TelaFatiEvent> chatStream(String prompt, Map<String, Object> options);

    /**
     * 以流式方式对话：聚合事件流中所有实现 {@code TextEvent} 的文本（即增量）， 完成后返回拼接结果；LLM_DONE 不实现 {@code
     * TextEvent}，不会重复拼接全文。
     *
     * @param prompt 用户输入文本
     * @param options 实现相关的选项
     * @return 完整回复文本
     */
    @Override
    default String chat(String prompt, Map<String, Object> options) {
        StringBuilder sb = new StringBuilder();
        for (TelaFatiEvent e : FlowCollectors.collectList(chatStream(prompt, options))) {
            if (e instanceof TextEvent t) sb.append(t.text());
        }
        return sb.toString();
    }
}
