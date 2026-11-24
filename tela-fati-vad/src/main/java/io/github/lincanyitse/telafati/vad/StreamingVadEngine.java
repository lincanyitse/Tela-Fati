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
}
