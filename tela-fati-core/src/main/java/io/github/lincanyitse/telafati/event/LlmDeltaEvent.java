package io.github.lincanyitse.telafati.event;

import java.util.Objects;

/**
 * LLM 流式生成增量：携带本次输出的文本片段。
 */
public final class LlmDeltaEvent extends TelaFatiEvent implements TextEvent {

    private final String text;

    public LlmDeltaEvent(String text) {
        super(EventType.LLM_DELTA);
        this.text = Objects.requireNonNull(text, "text must not be null");
    }

    @Override
    public String text() {
        return text;
    }
}
