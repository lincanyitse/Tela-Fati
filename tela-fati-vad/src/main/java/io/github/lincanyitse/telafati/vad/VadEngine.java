package io.github.lincanyitse.telafati.vad;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.engine.TelaEngine;

import java.util.List;

/**
 * 语音活动检测（非流式）：整段音频 → 语音段列表。
 */
public interface VadEngine extends TelaEngine {

    /**
     * 检测整段 PCM16 音频，返回按时间升序、不重叠的语音段。
     */
    List<SpeechSegment> detect(byte[] pcm);
}
