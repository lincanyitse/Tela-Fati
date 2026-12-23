package io.github.lincanyitse.telafati.codec;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.codec.nativeapi.NativeAudio;
import io.github.lincanyitse.telafati.codec.nativeapi.TelaAudioLibrary;

/**
 * SpeexDSP 音频预处理（造轮子音频处理链）：对任意 PCM16 单声道流做降噪（DENOISE）、自动增益（AGC）、 去混响（DEREVERB）与 VAD
 * 判决。内部跨包缓冲，任意字节分块输入都不会截断帧。
 */
public final class PcmPreprocessor implements AutoCloseable {

    private final int sampleRate;
    private final int frameSamples;
    private Pointer handle;

    /**
     * 创建预处理器（默认开启降噪、20ms 帧，单声道）。
     *
     * @param sampleRate 采样率（Hz，必须为正）
     */
    public PcmPreprocessor(int sampleRate) {
        this(builder(sampleRate));
    }

    private PcmPreprocessor(Builder b) {
        if (b.sampleRate <= 0) throw new IllegalArgumentException("sampleRate must be positive");
        this.sampleRate = b.sampleRate;
        NativeAudio.ensureLoaded();
        Pointer h =
                NativeAudio.createCodecHandle(
                        TelaAudioLibrary.TA_CODEC_PREPROCESS, TelaAudioLibrary.TA_DIR_ENCODE);
        try {
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_SAMPLE_RATE, sampleRate);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_CHANNELS, 1);
            int frameSamples = (int) Math.round(sampleRate * b.frameDurationMs / 1000.0);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_FRAME_SIZE_SAMPLES, frameSamples);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_DENOISE, b.denoise ? 1 : 0);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_AGC, b.agc ? 1 : 0);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_DEREVERB, b.dereverb ? 1 : 0);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_VAD, b.vad ? 1 : 0);
            NativeAudio.openHandle(h);
            this.handle = h;
            this.frameSamples = NativeAudio.getInt(h, TelaAudioLibrary.TA_PARAM_FRAME_SIZE_SAMPLES);
        } catch (Throwable t) {
            TelaAudioLibrary.ta_destroy(h);
            throw t;
        }
    }

    /**
     * 创建构建器（默认开启降噪、20ms 帧）。
     *
     * @param sampleRate 采样率（Hz）
     * @return 构建器实例
     */
    public static Builder builder(int sampleRate) {
        return new Builder(sampleRate);
    }

    /** {@link PcmPreprocessor} 的构建器。 */
    public static final class Builder {
        private final int sampleRate;
        private boolean denoise = true;
        private boolean agc;
        private boolean dereverb;
        private boolean vad;
        private double frameDurationMs = 20;

        private Builder(int sampleRate) {
            this.sampleRate = sampleRate;
        }

        /** 开关降噪。 */
        public Builder denoise(boolean on) {
            this.denoise = on;
            return this;
        }

        /** 开关自动增益（AGC）。 */
        public Builder agc(boolean on) {
            this.agc = on;
            return this;
        }

        /** 开关去混响。 */
        public Builder dereverb(boolean on) {
            this.dereverb = on;
            return this;
        }

        /** 开关 VAD 判决。 */
        public Builder vad(boolean on) {
            this.vad = on;
            return this;
        }

        /** 设置处理帧时长（毫秒，默认 20）。 */
        public Builder frameDurationMs(double ms) {
            this.frameDurationMs = ms;
            return this;
        }

        /** 构建预处理器实例。 */
        public PcmPreprocessor build() {
            return new PcmPreprocessor(this);
        }
    }

    /**
     * @return 采样率（Hz）
     */
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * @return 每帧采样数
     */
    public int frameSamples() {
        return frameSamples;
    }

    /** 处理任意长度 PCM16 LE；内部不足一帧的余量自动缓存，返回本次完整帧处理后的 PCM。 */
    public synchronized byte[] process(byte[] pcm16Le) {
        checkOpen();
        if (pcm16Le == null || pcm16Le.length == 0) return new byte[0];
        if ((pcm16Le.length & 1) != 0) throw new IllegalArgumentException("PCM16 字节数必须为偶数");
        short[] in = Pcm16.toShorts(pcm16Le);
        return processShorts(in);
    }

    /**
     * 处理任意长度 PCM16 采样；内部不足一帧的余量自动缓存， 返回本次完整帧处理后的 PCM（字节数不一定等于本次输入）。
     *
     * @param pcm PCM16 采样数组
     * @return 处理后的 PCM16 小端字节
     * @throws IllegalStateException 已关闭时
     */
    public synchronized byte[] processShorts(short[] pcm) {
        checkOpen();
        if (pcm.length == 0) return new byte[0];
        short[] out = new short[pcm.length + frameSamples];
        IntByReference outN = new IntByReference();
        NativeAudio.check(
                TelaAudioLibrary.ta_process_pcm(handle, pcm, pcm.length, out, out.length, outN),
                handle,
                "ta_process_pcm");
        return Pcm16.fromShorts(out, 0, outN.getValue());
    }

    /** 运行时开关降噪，返回设置值。 */
    public synchronized boolean setDenoise(boolean on) {
        checkOpen();
        NativeAudio.setInt(handle, TelaAudioLibrary.TA_PARAM_DENOISE, on ? 1 : 0);
        return on;
    }

    /** 重置内部帧缓冲与 native 状态。 */
    public synchronized void reset() {
        checkOpen();
        TelaAudioLibrary.ta_reset(handle);
    }

    private void checkOpen() {
        if (handle == null) throw new IllegalStateException("PcmPreprocessor 已关闭");
    }

    @Override
    public synchronized void close() {
        if (handle != null) {
            TelaAudioLibrary.ta_destroy(handle);
            handle = null;
        }
    }
}
