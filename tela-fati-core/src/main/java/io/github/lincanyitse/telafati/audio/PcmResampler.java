package io.github.lincanyitse.telafati.audio;

/**
 * PCM16（小端）线性插值重采样器。
 * 语音场景足够（如 44100→48000 供 Opus、16000 供识别），不追求 Hi-Fi 精度。
 */
public final class PcmResampler {

    private PcmResampler() {
    }

    /**
     * 重采样 PCM16 单声道音频。
     *
     * @param pcm16      小端 PCM16
     * @param fromRate   源采样率
     * @param toRate     目标采样率
     */
    public static byte[] resample(byte[] pcm16, int fromRate, int toRate) {
        if (fromRate <= 0 || toRate <= 0) {
            throw new IllegalArgumentException("采样率必须为正");
        }
        if (pcm16.length % 2 != 0) {
            throw new IllegalArgumentException("PCM16 字节数必须为偶数");
        }
        if (fromRate == toRate) {
            return pcm16.clone();
        }
        int srcSamples = pcm16.length / 2;
        if (srcSamples == 0) {
            return new byte[0];
        }
        int dstSamples = (int) ((long) srcSamples * toRate / fromRate);
        byte[] out = new byte[dstSamples * 2];
        for (int i = 0; i < dstSamples; i++) {
            double srcPos = (double) i * fromRate / toRate;
            int left = (int) srcPos;
            int right = Math.min(left + 1, srcSamples - 1);
            double frac = srcPos - left;
            int a = sample(pcm16, left);
            int b = sample(pcm16, right);
            int v = (int) Math.round(a + (b - a) * frac);
            v = Math.max(-32768, Math.min(32767, v));
            out[i * 2] = (byte) (v & 0xFF);
            out[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return out;
    }

    private static int sample(byte[] pcm, int index) {
        return (short) ((pcm[index * 2] & 0xFF) | (pcm[index * 2 + 1] << 8));
    }
}
