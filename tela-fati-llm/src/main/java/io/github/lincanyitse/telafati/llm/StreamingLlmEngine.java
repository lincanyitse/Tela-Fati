package io.github.lincanyitse.telafati.llm;

import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;

import java.util.Map;
import java.util.concurrent.Flow;
import java.util.stream.Collectors;

/**
 * 大语言模型对话（流式）：输出 {@link TelaFatiEvent} 事件流
 * （LLM_DELTA 文本增量、LLM_DONE 完成，事件类型由实现方约定）。
 */
public interface StreamingLlmEngine extends LlmEngine {

    /**
     * 流式生成，逐 token/块输出事件。
     */
    Flow.Publisher<TelaFatiEvent> chatStream(String prompt, Map<String, Object> options);

    @Override
    default String chat(String prompt, Map<String, Object> options) {
        return FlowCollectors.collectList(chatStream(prompt, options)).stream()
                .filter(TranscriptEvent.class::isInstance)
                .map(TranscriptEvent.class::cast)
                .map(TranscriptEvent::text)
                .collect(Collectors.joining());
    }
}
