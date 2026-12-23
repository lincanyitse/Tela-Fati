package io.github.lincanyitse.telafati.event;

import java.util.Objects;

/** LLM 流式增量文本事件：每次输出一段增量文本，类型为 {@code EventType.LLM_DELTA}。 */
public final class LlmDeltaEvent extends TelaFatiEvent implements TextEvent {

    private final String text;

    /**
     * @param text 增量文本片段，不能为空
     */
    public LlmDeltaEvent(String text) {
        super(EventType.LLM_DELTA);
        this.text = Objects.requireNonNull(text, "text must not be null");
    }

    @Override
    public String text() {
        return text;
    }
}
