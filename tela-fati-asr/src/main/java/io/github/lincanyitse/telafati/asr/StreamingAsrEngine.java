package io.github.lincanyitse.telafati.asr;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;

import java.util.List;
import java.util.concurrent.Flow;
import java.util.stream.Collectors;

/**
 * 自动语音识别（流式）：语音段流 → 事件流。
 * 输出 {@link TranscriptEvent}（PARTIAL_TRANSCRIPT 中间结果、FINAL_TRANSCRIPT 定稿）。
 */
public interface StreamingAsrEngine extends AsrEngine {

    /**
     * 订阅语音段流，输出识别事件流。一个输入段对应一个 FINAL_TRANSCRIPT，
     * 实现方支持中间结果时可先发射若干 PARTIAL_TRANSCRIPT。
     */
    Flow.Publisher<TelaFatiEvent> transcribe(Flow.Publisher<SpeechSegment> segments);

    @Override
    default String transcribe(SpeechSegment segment) {
        List<TelaFatiEvent> events = FlowCollectors.collectList(
                transcribe(FlowPublishers.fromIterable(List.of(segment))));
        return events.stream()
                .filter(TextEvent.class::isInstance)
                .map(TextEvent.class::cast)
                .filter(e -> !(e instanceof TranscriptEvent transcript) || !transcript.isPartial())
                .map(TextEvent::text)
                .collect(Collectors.joining());
    }
}
