package io.github.lincanyitse.telafati.tts;

import io.github.lincanyitse.telafati.engine.TelaEngine;

import java.util.Map;

/**
 * 语音合成（非流式）：整段文本 → 完整音频。
 */
public interface TtsEngine extends TelaEngine {

    /**
     * 合成整段文本，返回完整 PCM16 音频字节。options 可为空 Map。
     */
    byte[] synthesize(String text, Map<String, Object> options);
}
