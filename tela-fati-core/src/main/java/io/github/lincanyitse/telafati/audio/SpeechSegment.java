package io.github.lincanyitse.telafati.audio;

import java.util.Objects;

/**
 * VAD 切分出的语音段：单声道 PCM16 小端字节数组及时间戳信息。
 *
 * @param pcm 单声道 16bit 有符号小端 PCM 数据，不能为空
 * @param sampleRate 采样率（Hz），必须为正
 * @param startMs 段起始时间在原始音频流中的偏移（毫秒）
 * @param endMs 段结束时间偏移（毫秒），不得早于 startMs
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
