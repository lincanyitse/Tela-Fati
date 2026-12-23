package io.github.lincanyitse.telafati.asr;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.engine.TelaEngine;

/** 自动语音识别（非流式）：一段语音 → 识别文本。 */
public interface AsrEngine extends TelaEngine {

    /**
     * 识别一段完整语音。
     *
     * @param segment 语音段（PCM 数据与采样率见 {@link SpeechSegment}）
     * @return 识别文本
     */
    String transcribe(SpeechSegment segment);
}
