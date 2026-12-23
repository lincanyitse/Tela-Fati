package io.github.lincanyitse.telafati.event;

import java.util.Objects;

/** ASR 识别结果事件：区分中间结果（{@code PARTIAL_TRANSCRIPT}）与定稿结果（{@code FINAL_TRANSCRIPT}）。 */
public final class TranscriptEvent extends TelaFatiEvent implements TextEvent {

    private final String text;
    private final boolean partial;

    private TranscriptEvent(String text, boolean partial) {
        super(partial ? EventType.PARTIAL_TRANSCRIPT : EventType.FINAL_TRANSCRIPT);
        this.text = Objects.requireNonNull(text, "text must not be null");
        this.partial = partial;
    }

    /**
     * 创建中间（非定稿）识别结果事件。
     *
     * @param text 识别出的文本，不能为空
     * @return 类型为 {@code PARTIAL_TRANSCRIPT} 的事件
     */
    public static TranscriptEvent partialTranscript(String text) {
        return new TranscriptEvent(text, true);
    }

    /**
     * 创建定稿识别结果事件。
     *
     * @param text 识别出的文本，不能为空
     * @return 类型为 {@code FINAL_TRANSCRIPT} 的事件
     */
    public static TranscriptEvent finalTranscript(String text) {
        return new TranscriptEvent(text, false);
    }

    @Override
    public String text() {
        return text;
    }

    /**
     * @return 是否为中间（非定稿）结果
     */
    public boolean isPartial() {
        return partial;
    }
}
