package io.github.lincanyitse.telafati.event;

import io.github.lincanyitse.telafati.audio.SpeechSegment;

/** VAD 事件：SPEECH_START 在语音活动首窗即发（供 barge-in 打断）， SPEECH_SEGMENT 携带完整切分出的 {@link SpeechSegment}。 */
public final class VadEvent extends TelaFatiEvent {

    private final SpeechSegment segment;

    /**
     * @param type 事件类型（SPEECH_START / SPEECH_END / SPEECH_SEGMENT）
     * @param segment 语音段，仅 SPEECH_SEGMENT 事件携带，其余为 null
     */
    private VadEvent(EventType type, SpeechSegment segment) {
        super(type);
        this.segment = segment;
    }

    /**
     * 创建“语音活动开始”事件（不含语音段数据）。
     *
     * @return SPEECH_START 事件
     */
    public static VadEvent speechStart() {
        return new VadEvent(EventType.SPEECH_START, null);
    }

    /**
     * 创建“语音段结束”事件（不含语音段数据）。
     *
     * @return SPEECH_END 事件
     */
    public static VadEvent speechEnd() {
        return new VadEvent(EventType.SPEECH_END, null);
    }

    /**
     * 创建携带完整语音段的切分事件。
     *
     * @param segment 切分出的语音段
     * @return SPEECH_SEGMENT 事件
     */
    public static VadEvent segment(SpeechSegment segment) {
        return new VadEvent(EventType.SPEECH_SEGMENT, segment);
    }

    /**
     * @return 事件携带的语音段；SPEECH_START 与 SPEECH_END 事件返回 null
     */
    public SpeechSegment segment() {
        return segment;
    }
}
