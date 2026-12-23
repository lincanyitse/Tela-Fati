package io.github.lincanyitse.telafati.audio;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** PCM16（小端 16bit 有符号）与 float / short 数组之间的互转，批量 ByteBuffer 拷贝避免逐字节拼接。 */
public final class Pcm16 {

    private Pcm16() {}

    /**
     * 将整段 PCM16 字节数组转换为归一化 float 样本（除以 32768，范围约为 -1 到 1）。
     *
     * @param pcm 16bit 有符号小端 PCM 数据（小端、低字节在前）
     * @return 浮点样本数组，长度等于字节数的一半
     */
    public static float[] toFloats(byte[] pcm) {
        return toFloats(pcm, 0, pcm.length);
    }

    /**
     * 将指定范围的 PCM16 字节数组转换为归一化 float 样本。
     *
     * @param pcm 16bit 有符号小端 PCM 数据
     * @param offset 起始字节偏移
     * @param length 字节数，必须为偶数
     * @return 浮点样本数组，长度等于 {@code length / 2}
     * @throws IllegalArgumentException length 为奇数时抛出
     */
    public static float[] toFloats(byte[] pcm, int offset, int length) {
        if (length % 2 != 0) {
            throw new IllegalArgumentException("PCM16 length must be even");
        }
        float[] samples = new float[length / 2];
        for (int i = 0; i < samples.length; i++) {
            int j = offset + i * 2;
            short v = (short) ((pcm[j] & 0xFF) | (pcm[j + 1] << 8));
            samples[i] = v / 32768f;
        }
        return samples;
    }

    /**
     * 将归一化 float 样本（-1 到 1）转换为 PCM16 字节数组，超出范围的样本会被截断。
     *
     * @param samples 浮点样本数组
     * @return 16bit 有符号小端 PCM 字节数组，长度等于样本数的两倍
     */
    public static byte[] fromFloats(float[] samples) {
        byte[] out = new byte[samples.length * 2];
        for (int i = 0; i < samples.length; i++) {
            float clamped = Math.max(-1f, Math.min(1f, samples[i]));
            short v = (short) Math.round(clamped * 32767f);
            out[i * 2] = (byte) (v & 0xFF);
            out[i * 2 + 1] = (byte) (v >> 8);
        }
        return out;
    }

    /**
     * 将整段 PCM16 字节数组转换为 short 样本。
     *
     * @param pcm 16bit 有符号小端 PCM 数据
     * @return short 样本数组，长度等于字节数的一半
     */
    public static short[] toShorts(byte[] pcm) {
        return toShorts(pcm, 0, pcm.length);
    }

    /**
     * @param pcm PCM16 数据
     * @param offset 起始字节偏移
     * @param lengthBytes 字节数（必须为偶数）
     * @return short 样本数组
     * @throws IllegalArgumentException lengthBytes 为奇数时抛出
     */
    public static short[] toShorts(byte[] pcm, int offset, int lengthBytes) {
        if ((lengthBytes & 1) != 0) {
            throw new IllegalArgumentException("PCM16 byte length must be even: " + lengthBytes);
        }
        short[] out = new short[lengthBytes / 2];
        ByteBuffer.wrap(pcm, offset, lengthBytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer()
                .get(out);
        return out;
    }

    /**
     * 将 short 样本数组转换为 PCM16 字节数组（小端）。
     *
     * @param samples short 样本数组
     * @return 16bit 有符号小端 PCM 字节数组，长度等于样本数的两倍
     */
    public static byte[] fromShorts(short[] samples) {
        return fromShorts(samples, 0, samples.length);
    }

    /**
     * 将 short 样本数组的指定范围转换为 PCM16 字节数组（小端）。
     *
     * @param samples short 样本数组
     * @param offset 起始样本偏移
     * @param length 样本数
     * @return 16bit 有符号小端 PCM 字节数组，长度等于 {@code length * 2}
     */
    public static byte[] fromShorts(short[] samples, int offset, int length) {
        byte[] out = new byte[length * 2];
        ByteBuffer.wrap(out)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer()
                .put(samples, offset, length);
        return out;
    }

    /**
     * 多声道交错 PCM16 混音为单声道（逐样本均值）。
     *
     * @param pcm 交错排列的多声道 PCM16 数据
     * @param channels 声道数，必须为正；为 1 时直接返回副本
     * @return 单声道 PCM16 字节数组（新数组）
     * @throws IllegalArgumentException channels 非正时抛出
     */
    public static byte[] downmixToMono(byte[] pcm, int channels) {
        if (channels == 1) {
            return pcm.clone();
        }
        if (channels <= 0) {
            throw new IllegalArgumentException("channels must be positive");
        }
        short[] inter = toShorts(pcm);
        int frames = inter.length / channels;
        short[] mono = new short[frames];
        for (int f = 0; f < frames; f++) {
            long sum = 0;
            int base = f * channels;
            for (int c = 0; c < channels; c++) {
                sum += inter[base + c];
            }
            mono[f] = (short) (sum / channels);
        }
        return fromShorts(mono);
    }
}
