package io.github.lincanyitse.telafati.vad;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.VadEvent;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.util.List;
import java.util.concurrent.Flow;

/** 语音活动检测（流式）：音频帧流 → 语音段流 / VAD 事件流。 实现方内部处理跨包字节余量，允许上游传入任意大小的 PCM16 块。 */
public interface StreamingVadEngine extends VadEngine {

    /**
     * 流式检测：订阅音频帧流并输出语音段流。 实现方内部处理跨包字节余量，允许上游传入任意大小的 PCM16 块。
     *
     * @param audioStream PCM16 音频块发布者
     * @return 语音段发布者
     */
    Flow.Publisher<SpeechSegment> detect(Flow.Publisher<byte[]> audioStream);

    /** 参考单帧字节数（用于外部切帧提示；detect 内部仍会按实现窗口重组）。 */
    int frameBytes();

    /**
     * 以流式方式检测一整段 PCM：内部切分、收集全部语音段后返回。
     *
     * @param pcm 16bit 有符号小端 PCM 数据
     * @return 全部语音段列表
     */
    @Override
    default List<SpeechSegment> detect(byte[] pcm) {
        return FlowCollectors.collectList(detect(FlowPublishers.fromIterable(List.of(pcm))));
    }

    /** 事件流：SPEECH_START / SPEECH_END / SPEECH_SEGMENT。 */
    default Flow.Publisher<VadEvent> detectEvents(Flow.Publisher<byte[]> audioStream) {
        throw new UnsupportedOperationException("该 VAD 实现不支持事件流");
    }
}
