package io.github.lincanyitse.telafati.vad;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.engine.TelaEngine;
import java.util.List;

/** 语音活动检测（非流式）：整段 PCM16 音频 → 语音段列表。 */
public interface VadEngine extends TelaEngine {

    /**
     * 检测整段 PCM16 音频中的语音段。
     *
     * @param pcm 16bit 有符号小端 PCM 数据（采样率以实现约定为准，通常 16kHz 单声道）
     * @return 按时间顺序切分出的语音段列表（可能为空）
     */
    List<SpeechSegment> detect(byte[] pcm);
}
