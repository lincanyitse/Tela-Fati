package io.github.lincanyitse.telafati.codec;

/**
 * 解码后的音频：PCM16 小端字节 + 实际采样率与声道数。
 *
 * @param pcm PCM16 小端字节数组
 * @param sampleRate 实际采样率（Hz，必须为正）
 * @param channels 声道数（必须为正）
 */
public record PcmAudio(byte[] pcm, int sampleRate, int channels) {

    /**
     * 紧凑构造器：校验参数（pcm 非空、采样率与声道数为正）。
     *
     * @throws IllegalArgumentException 参数非法时
     */
    public PcmAudio {
        if (pcm == null || sampleRate <= 0 || channels <= 0) {
            throw new IllegalArgumentException("invalid PcmAudio arguments");
        }
    }
}
