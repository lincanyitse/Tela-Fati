package io.github.lincanyitse.telafati.audio;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * PCM 音频切帧工具。
 */
public final class PcmFrames {

    private PcmFrames() {
    }

    /**
     * 拼接两段 PCM 字节。
     */
    public static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /**
     * 把整段 PCM 切成定长帧；尾部不足一帧的余数丢弃。
     *
     * @param pcm       PCM16 字节
     * @param frameBytes 每帧字节数（如 20ms × 采样率 × 2）
     */
    public static List<byte[]> split(byte[] pcm, int frameBytes) {
        if (frameBytes <= 0) {
            throw new IllegalArgumentException("frameBytes must be positive");
        }
        int fullFrames = pcm.length / frameBytes;
        List<byte[]> frames = new ArrayList<>(fullFrames);
        for (int i = 0; i < fullFrames; i++) {
            frames.add(Arrays.copyOfRange(pcm, i * frameBytes, (i + 1) * frameBytes));
        }
        return frames;
    }
}
