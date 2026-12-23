package io.github.lincanyitse.telafati.tts;

import io.github.lincanyitse.telafati.engine.TelaEngine;
import java.util.Map;

/** 语音合成（非流式）：整段文本 → 完整音频字节（格式见 {@link #outputEncoding()}）。 */
public interface TtsEngine extends TelaEngine {

    /**
     * 合成整段文本的音频。
     *
     * @param text 待合成文本
     * @param options 实现相关的选项（如音色、语速等）；可为 null，含义由实现定义
     * @return 完整音频字节，格式见 {@link #outputEncoding()}、{@link #outputSampleRate()}、{@link
     *     #outputChannels()}
     */
    byte[] synthesize(String text, Map<String, Object> options);

    /**
     * 输出音频编码。
     *
     * @return "pcm16"（小端 16bit）或 "mp3" 等
     */
    default String outputEncoding() {
        return "pcm16";
    }

    /**
     * 输出音频采样率。
     *
     * @return 采样率（Hz），默认 24000
     */
    default int outputSampleRate() {
        return 24000;
    }

    /**
     * 输出音频声道数。
     *
     * @return 声道数，默认 1（单声道）
     */
    default int outputChannels() {
        return 1;
    }
}
