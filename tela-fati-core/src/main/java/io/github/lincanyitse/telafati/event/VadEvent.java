package io.github.lincanyitse.telafati.event;

import io.github.lincanyitse.telafati.audio.SpeechSegment;

/**
 * VAD 事件：语音开始/结束的即时信号，或切分完成的语音段。
 * SPEECH_START 在检测到语音的首个窗口即发出（早于段完成），供打断（barge-in）使用。
 */
public final class VadEvent extends TelaFatiEvent {

    private final SpeechSegment segment;

    private VadEvent(EventType type, SpeechSegment segment) {
        super(type);
        this.segment = segment;
    }

    public static VadEvent speechStart() {
        return new VadEvent(EventType.SPEECH_START, null);
    }

    public static VadEvent speechEnd() {
        return new VadEvent(EventType.SPEECH_END, null);
    }

    public static VadEvent segment(SpeechSegment segment) {
        return new VadEvent(EventType.SPEECH_SEGMENT, segment);
    }

    /** 仅 SPEECH_SEGMENT 类型非空。 */
    public SpeechSegment segment() {
        return segment;
    }
}
