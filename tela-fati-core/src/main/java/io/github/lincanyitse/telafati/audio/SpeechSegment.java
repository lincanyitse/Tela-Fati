package io.github.lincanyitse.telafati.audio;

import java.util.Objects;

/**
 * 一段语音：VAD 从连续音频中切分出的语音区间，PCM16 原始字节。
 *
 * @param pcm        语音数据的 PCM16 字节
 * @param sampleRate 采样率（Hz）
 * @param startMs    相对输入音频流的起始时间（毫秒）
 * @param endMs      相对输入音频流的结束时间（毫秒）
 */
public record SpeechSegment(byte[] pcm, int sampleRate, long startMs, long endMs) {

    public SpeechSegment {
        Objects.requireNonNull(pcm, "pcm must not be null");
        if (sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be positive");
        }
        if (endMs < startMs) {
            throw new IllegalArgumentException("endMs must not be before startMs");
        }
    }
}
