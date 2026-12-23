package io.github.lincanyitse.telafati.codec;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.codec.nativeapi.NativeAudio;
import io.github.lincanyitse.telafati.codec.nativeapi.TelaAudioLibrary;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * Speex 编码器：JNA Direct Mapping -> 自研 C wrapper（libspeex + 可选 SpeexDSP 预处理降噪）。 支持 NB(8k) / WB(16k) /
 * UWB(32k)，单声道；支持质量、VBR、ABR、1 字节长度头兼容与 SpeexHeader 获取。
 */
public final class SpeexEncoder implements AudioEncoder {

    private final int sampleRate;
    private final int frameSamples;
    private final int frameBytes;
    private Pointer handle;
    private final byte[] outBuf = new byte[8192];

    /**
     * 创建 Speex 编码器（默认质量 8，单声道）。
     *
     * @param sampleRate 采样率，须为 8000(NB)/16000(WB)/32000(UWB) Hz
     * @throws IllegalArgumentException 采样率非法时
     * @throws AudioCodecException 当前 native 库未编译 Speex 支持时
     */
    public SpeexEncoder(int sampleRate) {
        this(builder(sampleRate));
    }

    private SpeexEncoder(Builder b) {
        this.sampleRate = b.sampleRate;
        checkSampleRate(sampleRate);
        NativeAudio.ensureLoaded();
        if (TelaAudioLibrary.ta_has_codec(
                        TelaAudioLibrary.TA_CODEC_SPEEX, TelaAudioLibrary.TA_DIR_ENCODE)
                != 1) {
            throw new AudioCodecException(
                    TelaAudioLibrary.TA_ERR_NOT_SUPPORTED, "native 未编译 Speex 支持");
        }
        Pointer h =
                NativeAudio.createCodecHandle(
                        TelaAudioLibrary.TA_CODEC_SPEEX, TelaAudioLibrary.TA_DIR_ENCODE);
        try {
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_SAMPLE_RATE, sampleRate);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_CHANNELS, 1);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_QUALITY, b.quality);
            if (b.vbr == 1) {
                NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_VBR, 1);
                NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_VBR_QUALITY, b.vbrQuality);
            } else if (b.vbr == 0) {
                NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_VBR, 0);
            }
            if (b.bitrate > 0) NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_BITRATE, b.bitrate);
            if (b.denoise) NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_DENOISE, 1);
            if (b.agc) NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_AGC, 1);
            if (b.lengthHeader)
                NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_ADD_LENGTH_HEADER, 1);
            NativeAudio.openHandle(h);
            this.handle = h;
            this.frameSamples = NativeAudio.getInt(h, TelaAudioLibrary.TA_PARAM_FRAME_SIZE_SAMPLES);
            this.frameBytes = NativeAudio.getInt(h, TelaAudioLibrary.TA_PARAM_FRAME_BYTES);
        } catch (Throwable t) {
            TelaAudioLibrary.ta_destroy(h);
            throw t;
        }
    }

    /**
     * 创建构建器（默认质量 8）。
     *
     * @param sampleRate 采样率，须为 8000/16000/32000 Hz
     * @return 构建器实例
     */
    public static Builder builder(int sampleRate) {
        return new Builder(sampleRate);
    }

    /** {@link SpeexEncoder} 的构建器。 */
    public static final class Builder {
        private final int sampleRate;
        private int quality = 8;
        private int vbr = -1;
        private int vbrQuality = 8;
        private int bitrate;
        private boolean denoise;
        private boolean agc;
        private boolean lengthHeader;

        private Builder(int sampleRate) {
            this.sampleRate = sampleRate;
        }

        /**
         * 设置编码质量（0–10）。
         *
         * @throws IllegalArgumentException 超出 0–10 范围时
         */
        public Builder quality(int q) {
            if (q < 0 || q > 10) throw new IllegalArgumentException("Speex quality 0..10");
            this.quality = q;
            return this;
        }

        /** 开关 VBR。 */
        public Builder vbr(boolean enabled) {
            this.vbr = enabled ? 1 : 0;
            return this;
        }

        /** 设置 VBR 质量并隐式开启 VBR。 */
        public Builder vbrQuality(int q) {
            this.vbrQuality = q;
            this.vbr = 1;
            return this;
        }

        /** Speex ABR 目标码率（bps），>0 时生效。 */
        public Builder bitrate(int bps) {
            this.bitrate = bps;
            return this;
        }

        /** 开关 SpeexDSP 降噪。 */
        public Builder denoise(boolean enabled) {
            this.denoise = enabled;
            return this;
        }

        /** 开关自动增益（AGC）。 */
        public Builder agc(boolean enabled) {
            this.agc = enabled;
            return this;
        }

        /** 编码包前加 1 字节长度头（兼容部分嵌入式/传输协议）。 */
        public Builder lengthHeader(boolean enabled) {
            this.lengthHeader = enabled;
            return this;
        }

        /** 构建编码器实例。 */
        public SpeexEncoder build() {
            return new SpeexEncoder(this);
        }
    }

    @Override
    public int sampleRate() {
        return sampleRate;
    }

    @Override
    public int channels() {
        return 1;
    }

    /**
     * @return 每帧采样数（由 native 按采样率决定）
     */
    public int frameSamples() {
        return frameSamples;
    }

    @Override
    public int frameBytes() {
        return frameBytes;
    }

    /**
     * 编码恰好一帧 PCM16 LE 字节。
     *
     * @param pcm16Le 长度必须精确等于 {@link #frameBytes()}
     * @return Speex 包字节
     * @throws IllegalArgumentException 长度不等于单帧字节数时
     * @throws IllegalStateException 已关闭时
     */
    public synchronized byte[] encodeFrame(byte[] pcm16Le) {
        checkOpen();
        if (pcm16Le.length != frameBytes) {
            throw new IllegalArgumentException(
                    "Speex 单帧需 " + frameBytes + " 字节，实际 " + pcm16Le.length);
        }
        short[] s = Pcm16.toShorts(pcm16Le);
        IntByReference outBytes = new IntByReference();
        NativeAudio.check(
                TelaAudioLibrary.ta_encode_packet(
                        handle, s, frameSamples, outBuf, outBuf.length, outBytes),
                handle,
                "ta_encode_packet(speex)");
        return Arrays.copyOf(outBuf, outBytes.getValue());
    }

    /** SpeexHeader 包（裸流写文件/拼接时使用，前 80 字节左右，以 "Speex " 开头）。 */
    public synchronized byte[] headerPacket() {
        checkOpen();
        return NativeAudio.getData(handle, TelaAudioLibrary.TA_PARAM_HEADER_DATA);
    }

    static void checkSampleRate(int sampleRate) {
        if (sampleRate != 8000 && sampleRate != 16000 && sampleRate != 32000) {
            throw new IllegalArgumentException(
                    "Speex 采样率须为 8000(NB) / 16000(WB) / 32000(UWB): " + sampleRate);
        }
    }

    @Override
    public Flow.Publisher<byte[]> encode(Flow.Publisher<byte[]> pcm16Frames) {
        Objects.requireNonNull(pcm16Frames, "pcm16Frames");
        return subscriber ->
                pcm16Frames.subscribe(
                        new ReframingSubscriber(frameBytes, this::encodeFrame, subscriber));
    }

    private void checkOpen() {
        if (handle == null) throw new IllegalStateException("SpeexEncoder 已关闭");
    }

    @Override
    public String name() {
        return "native-speex-encoder";
    }

    @Override
    public boolean isRunning() {
        return handle != null;
    }

    @Override
    public synchronized void close() {
        if (handle != null) {
            TelaAudioLibrary.ta_destroy(handle);
            handle = null;
        }
    }
}
