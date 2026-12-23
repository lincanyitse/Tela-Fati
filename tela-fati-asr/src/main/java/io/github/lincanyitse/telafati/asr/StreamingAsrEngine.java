package io.github.lincanyitse.telafati.asr;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.util.List;
import java.util.concurrent.Flow;

/** 自动语音识别（流式）：语音段流 → 识别事件流（PARTIAL_TRANSCRIPT / FINAL_TRANSCRIPT）。 */
public interface StreamingAsrEngine extends AsrEngine {

    /**
     * 流式识别：订阅语音段流，输出识别事件流（PARTIAL_TRANSCRIPT 中间结果与 FINAL_TRANSCRIPT 定稿结果）。
     *
     * @param segments 语音段发布者
     * @return 识别事件发布者（{@code TelaFatiEvent}，元素通常为 {@code TranscriptEvent}）
     */
    Flow.Publisher<TelaFatiEvent> transcribe(Flow.Publisher<SpeechSegment> segments);

    /**
     * 以流式方式识别单个语音段：收集事件流中全部定稿（非 partial）文本拼接返回，忽略中间结果。
     *
     * @param segment 语音段
     * @return 识别文本（去除首尾空白）
     */
    @Override
    default String transcribe(SpeechSegment segment) {
        List<TelaFatiEvent> events =
                FlowCollectors.collectList(
                        transcribe(FlowPublishers.fromIterable(List.of(segment))));
        StringBuilder sb = new StringBuilder();
        for (TelaFatiEvent e : events) {
            if (e instanceof TranscriptEvent t && !t.isPartial()) {
                sb.append(t.text());
            }
        }
        return sb.toString().strip();
    }
}
