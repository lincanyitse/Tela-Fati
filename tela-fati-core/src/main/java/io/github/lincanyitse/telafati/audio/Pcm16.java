package io.github.lincanyitse.telafati.audio;

/**
 * PCM16 与 float 采样之间的互转。
 * 字节序为小端（WAV / 麦克风 PCM16 标准布局），float 范围为 [-1, 1]。
 */
public final class Pcm16 {

    private Pcm16() {
    }

    /**
     * PCM16 字节（小端）→ float 采样。
     */
    public static float[] toFloats(byte[] pcm) {
        return toFloats(pcm, 0, pcm.length);
    }

    /**
     * PCM16 字节（小端）→ float 采样，从 offset 开始取 length 字节。
     */
    public static float[] toFloats(byte[] pcm, int offset, int length) {
        if (length % 2 != 0) {
            throw new IllegalArgumentException("PCM16 length must be even");
        }
        float[] samples = new float[length / 2];
        for (int i = 0; i < samples.length; i++) {
            int lo = pcm[offset + i * 2] & 0xFF;
            int hi = pcm[offset + i * 2 + 1];
            samples[i] = (short) ((hi << 8) | lo) / 32768f;
        }
        return samples;
    }

    /**
     * float 采样 → PCM16 字节（小端）。
     */
    public static byte[] fromFloats(float[] samples) {
        byte[] pcm = new byte[samples.length * 2];
        for (int i = 0; i < samples.length; i++) {
            float clamped = Math.max(-1f, Math.min(1f, samples[i]));
            int v = Math.round(clamped * 32767f);
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return pcm;
    }
}
