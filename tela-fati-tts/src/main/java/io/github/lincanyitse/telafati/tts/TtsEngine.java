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

    /**
     * 输出音频编码：{@code "pcm16"}（默认）或 {@code "mp3"} 等。
     * 需要 PCM 的消费方（如 Realtime 服务端、扬声器直放）按此判断能力。
     */
    default String outputEncoding() {
        return "pcm16";
    }

    /**
     * 输出采样率（Hz），{@link #outputEncoding()} 为 pcm16 时有效。
     */
    default int outputSampleRate() {
        return 24000;
    }
}
