package io.github.lincanyitse.telafati.vad;

import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;

import java.util.List;
import java.util.concurrent.Flow;

/**
 * 语音活动检测（流式）：音频帧流 → 语音段流。
 * 语音段在检测到话语结束时发出。
 */
public interface StreamingVadEngine extends VadEngine {

    /**
     * 订阅音频帧流，输出语音段流。
     *
     * @param audioStream PCM16 音频帧流，帧大小见 {@link #frameBytes()}
     */
    Flow.Publisher<SpeechSegment> detect(Flow.Publisher<byte[]> audioStream);

    /**
     * 单帧字节数（如 20ms PCM16 = sampleRate × 0.02 × 2），
     * 供 {@link #detect(byte[])} 默认桥接切帧使用。
     */
    int frameBytes();

    @Override
    default List<SpeechSegment> detect(byte[] pcm) {
        return FlowCollectors.collectList(detect(FlowPublishers.fromIterable(PcmFrames.split(pcm, frameBytes()))));
    }

    /**
     * 事件流：语音开始/结束的即时信号（SPEECH_START 早于段完成，供打断使用）
     * 与切分完成的语音段（SPEECH_SEGMENT，携带 {@link SpeechSegment}）。
     * 单订阅语义与 {@link #detect} 一致。默认不支持。
     */
    default Flow.Publisher<io.github.lincanyitse.telafati.event.VadEvent> detectEvents(
            Flow.Publisher<byte[]> audioStream) {
        throw new UnsupportedOperationException("该 VAD 实现不支持事件流");
    }
}
