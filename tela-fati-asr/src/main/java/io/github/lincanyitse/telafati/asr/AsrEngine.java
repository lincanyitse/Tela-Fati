package io.github.lincanyitse.telafati.asr;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.engine.TelaEngine;

/**
 * 自动语音识别（非流式）：一段语音 → 识别文本。
 */
public interface AsrEngine extends TelaEngine {

    /**
     * 识别一段语音，返回定稿文本。
     */
    String transcribe(SpeechSegment segment);
}
