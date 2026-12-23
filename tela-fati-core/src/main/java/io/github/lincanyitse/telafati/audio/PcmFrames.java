package io.github.lincanyitse.telafati.audio;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** PCM 帧工具：按采样率 / 声道数 / 帧时长计算帧字节数，提供切分与拼接。 */
public final class PcmFrames {

    private PcmFrames() {}

    /**
     * 计算一帧 PCM16 的字节数。
     *
     * @param sampleRate 采样率（Hz）
     * @param channels 声道数
     * @param frameDurationMs 单帧时长（毫秒）
     * @return 一帧的字节数（采样率 * 帧时长 / 1000 * 声道数 * 2，整数除法）
     */
    public static int frameBytes(int sampleRate, int channels, int frameDurationMs) {
        return sampleRate * frameDurationMs / 1000 * channels * 2;
    }

    /**
     * 拼接两段 PCM 字节数组，返回新数组（任一输入为空时返回另一段的副本）。
     *
     * @param a 第一段 PCM 数据
     * @param b 第二段 PCM 数据
     * @return 拼接后的新数组，不会修改入参
     */
    public static byte[] concat(byte[] a, byte[] b) {
        if (a.length == 0) return b.clone();
        if (b.length == 0) return a.clone();
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /**
     * 切分为定长帧，尾部不足一帧的余量丢弃。
     *
     * @param pcm PCM 数据
     * @param frameBytes 每帧字节数，必须为正
     * @return 定长帧列表（每帧为独立副本）
     * @throws IllegalArgumentException frameBytes 非正时抛出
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
