package io.github.lincanyitse.telafati.event;

import java.util.Objects;

/**
 * 识别文本事件：ASR 输出。partial 为中间结果，final 为定稿结果。
 */
public final class TranscriptEvent extends TelaFatiEvent implements TextEvent {

    private final String text;
    private final boolean partial;

    private TranscriptEvent(String text, boolean partial) {
        super(partial ? EventType.PARTIAL_TRANSCRIPT : EventType.FINAL_TRANSCRIPT);
        this.text = Objects.requireNonNull(text, "text must not be null");
        this.partial = partial;
    }

    public static TranscriptEvent partialTranscript(String text) {
        return new TranscriptEvent(text, true);
    }

    public static TranscriptEvent finalTranscript(String text) {
        return new TranscriptEvent(text, false);
    }

    @Override
    public String text() {
        return text;
    }

    public boolean isPartial() {
        return partial;
    }
}
