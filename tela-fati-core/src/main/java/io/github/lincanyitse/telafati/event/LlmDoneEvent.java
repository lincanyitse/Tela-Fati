package io.github.lincanyitse.telafati.event;

/** LLM 生成完成事件。刻意不实现 {@link TextEvent}，避免 default chat() 聚合增量文本时重复拼接全文。 */
public final class LlmDoneEvent extends TelaFatiEvent {

    private final String fullText;
    private final String finishReason;

    /**
     * @param fullText 本次生成的完整文本，允许为 null（按空串处理）
     * @param finishReason 结束原因（如 "stop"），允许为 null（按 "stop" 处理）
     */
    public LlmDoneEvent(String fullText, String finishReason) {
        super(EventType.LLM_DONE);
        this.fullText = fullText == null ? "" : fullText;
        this.finishReason = finishReason == null ? "stop" : finishReason;
    }

    /**
     * @return 本次生成的完整文本
     */
    public String fullText() {
        return fullText;
    }

    /**
     * @return 结束原因（例如 "stop" 正常结束）
     */
    public String finishReason() {
        return finishReason;
    }
}
