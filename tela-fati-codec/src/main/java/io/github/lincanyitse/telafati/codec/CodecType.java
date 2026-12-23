package io.github.lincanyitse.telafati.codec;

import java.util.Locale;

/**
 * 编解码器类型标识：与 C wrapper 的 {@code TA_CODEC_*} 常量一一对应。
 *
 * <p>{@link #code()} 用于 JNA 边界传递，{@link #formatName()} 返回小写格式名（如 {@code "opus"}）。
 */
public enum CodecType {
    /** 未知/未指定类型。 */
    UNKNOWN(0),
    /** Opus 音频编解码。 */
    OPUS(1),
    /** MP3 音频编解码。 */
    MP3(2),
    /** Speex 音频编解码。 */
    SPEEX(3),
    /** WAV 容器读写。 */
    WAV(4),
    /** SpeexDSP 预处理（降噪/AGC/VAD 等）。 */
    PREPROCESS(5);

    private final int code;

    CodecType(int code) {
        this.code = code;
    }

    /**
     * 返回 C 层对应的 {@code TA_CODEC_*} 常量值。
     *
     * @return 编解码器类型码
     */
    public int code() {
        return code;
    }

    /**
     * 返回小写格式名（如 {@code "opus"}、{@code "mp3"}），按 {@link Locale#ROOT} 转小写。
     *
     * @return 小写格式名
     */
    public String formatName() {
        return name().toLowerCase(Locale.ROOT);
    }
}
