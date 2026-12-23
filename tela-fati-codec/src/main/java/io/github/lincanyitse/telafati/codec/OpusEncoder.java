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
 * Opus 编码器：JNA Direct Mapping -> 自研 C wrapper（静态内嵌 libopus，符号隐藏，无 opus-java 依赖）。
 * 支持全采样率（8k/12k/16k/24k/48k）、2.5ms–120ms 帧长、码率/复杂度/VBR/应用模式/信号类型配置。 句柄非线程安全，公开方法均同步串行化；close 幂等。
 */
public final class OpusEncoder implements AudioEncoder {

    private final int sampleRate;
    private final int channels;
    private final int frameSamples;
    private final int frameBytes;
    private final double frameDurationMs;
    private final int lookaheadSamples;

    private Pointer handle;
    private final byte[] outBuf = new byte[65536];
    private final IntByReference outBytes = new IntByReference();

    /**
     * 创建 Opus 编码器，默认帧长 20ms。
     *
     * @param sampleRate 采样率，须为 8000/12000/16000/24000/48000 Hz
     * @param channels 声道数（1 或 2）
     * @param bitrate 目标码率（bps）
     * @throws IllegalArgumentException 采样率/声道数/帧长非法时
     */
    public OpusEncoder(int sampleRate, int channels, int bitrate) {
        this(sampleRate, channels, bitrate, 20);
    }

    /**
     * 创建 Opus 编码器。
     *
     * @param sampleRate 采样率，须为 8000/12000/16000/24000/48000 Hz
     * @param channels 声道数（1 或 2）
     * @param bitrate 目标码率（bps）
     * @param frameDurationMs 帧时长（毫秒），支持 2.5/5/10/20/40/60/80/100/120
     * @throws IllegalArgumentException 采样率/声道数/帧长非法时
     */
    public OpusEncoder(int sampleRate, int channels, int bitrate, int frameDurationMs) {
        this(builder(sampleRate, channels).bitrate(bitrate).frameDurationMs(frameDurationMs));
    }

    private OpusEncoder(Builder b) {
        this.sampleRate = b.sampleRate;
        this.channels = b.channels;
        this.frameSamples =
                b.frameSamples > 0
                        ? b.frameSamples
                        : (int) Math.round(b.sampleRate * b.frameDurationMs / 1000.0);
        this.frameDurationMs = (double) frameSamples * 1000.0 / sampleRate;
        this.frameBytes = frameSamples * channels * 2;
        validate(sampleRate, channels, frameSamples);

        Pointer h =
                NativeAudio.createCodecHandle(
                        TelaAudioLibrary.TA_CODEC_OPUS, TelaAudioLibrary.TA_DIR_ENCODE);
        try {
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_SAMPLE_RATE, sampleRate);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_CHANNELS, channels);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_FRAME_SIZE_SAMPLES, frameSamples);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_APPLICATION, b.application.code());
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_OPUS_SIGNAL, b.signalCode);
            if (b.bitrate > 0) NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_BITRATE, b.bitrate);
            if (b.complexity >= 0)
                NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_COMPLEXITY, b.complexity);
            if (b.vbr >= 0) NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_VBR, b.vbr);
            NativeAudio.openHandle(h);
            this.handle = h;
            this.lookaheadSamples = NativeAudio.getInt(h, TelaAudioLibrary.TA_PARAM_LOOKAHEAD);
        } catch (Throwable t) {
            TelaAudioLibrary.ta_destroy(h);
            throw t;
        }
    }

    /**
     * 创建构建器（默认 32kbps、20ms 帧、VOIP 模式）。
     *
     * @param sampleRate 采样率，须为 8000/12000/16000/24000/48000 Hz
     * @param channels 声道数（1 或 2）
     * @return 构建器实例
     */
    public static Builder builder(int sampleRate, int channels) {
        return new Builder(sampleRate, channels);
    }

    /** {@link OpusEncoder} 的构建器。 */
    public static final class Builder {
        private final int sampleRate;
        private final int channels;
        private int bitrate = 32000;
        private double frameDurationMs = 20.0;
        private int frameSamples;
        private int complexity = -1;
        private int vbr = -1;
        private OpusApplication application = OpusApplication.VOIP;
        private int signalCode; // 0 auto, 1 voice, 2 music

        private Builder(int sampleRate, int channels) {
            this.sampleRate = sampleRate;
            this.channels = channels;
        }

        /** 设置目标码率（bps）。 */
        public Builder bitrate(int bps) {
            this.bitrate = bps;
            return this;
        }

        /** 设置帧时长（毫秒）；与 {@link #frameSamples(int)} 互斥，后设置者生效。 */
        public Builder frameDurationMs(double ms) {
            this.frameDurationMs = ms;
            this.frameSamples = 0;
            return this;
        }

        /** 直接指定每声道帧样本数（如 48kHz 2.5ms = 120）。 */
        public Builder frameSamples(int samples) {
            this.frameSamples = samples;
            return this;
        }

        /**
         * 设置编码复杂度（0–10，越高音质越好、耗时越长）。
         *
         * @throws IllegalArgumentException 超出 0–10 范围时
         */
        public Builder complexity(int c) {
            if (c < 0 || c > 10) throw new IllegalArgumentException("complexity 需在 0–10: " + c);
            this.complexity = c;
            return this;
        }

        /** 开关 VBR（可变码率）。 */
        public Builder vbr(boolean vbr) {
            this.vbr = vbr ? 1 : 0;
            return this;
        }

        /** 设置应用模式（默认 {@link OpusApplication#VOIP}）。 */
        public Builder application(OpusApplication app) {
            this.application = Objects.requireNonNull(app);
            return this;
        }

        /** 设置信号类型提示：{@code true} 语音，{@code false} 音乐。 */
        public Builder voiceSignal(boolean voice) {
            this.signalCode = voice ? 1 : 2;
            return this;
        }

        /** 构建编码器实例。 */
        public OpusEncoder build() {
            return new OpusEncoder(this);
        }
    }

    private static void validate(int sampleRate, int channels, int frameSamples) {
        validateRateAndChannels(sampleRate, channels);
        double ms = (double) frameSamples * 1000.0 / sampleRate;
        boolean ok = false;
        double[] allowed = {2.5, 5, 10, 20, 40, 60, 80, 100, 120};
        for (double m : allowed) {
            if (Math.abs(ms - m) < 1e-6) {
                ok = true;
                break;
            }
        }
        if (!ok) {
            throw new IllegalArgumentException(
                    "非法 Opus 帧样本数: frameSamples="
                            + frameSamples
                            + " ("
                            + ms
                            + "ms)，支持 2.5/5/10/20/40/60/80/100/120ms");
        }
    }

    static void validateRateAndChannels(int sampleRate, int channels) {
        if (!isOpusRate(sampleRate)) {
            throw new IllegalArgumentException(
                    "Opus 采样率须为 8000/12000/16000/24000/48000: " + sampleRate);
        }
        if (channels != 1 && channels != 2) {
            throw new IllegalArgumentException("Opus 声道数须为 1 或 2: " + channels);
        }
    }

    /** 判断采样率是否为 Opus 支持的五种采样率之一（8000/12000/16000/24000/48000 Hz）。 */
    public static boolean isOpusRate(int r) {
        return r == 8000 || r == 12000 || r == 16000 || r == 24000 || r == 48000;
    }

    /**
     * @return 每声道帧样本数
     */
    public int frameSamples() {
        return frameSamples;
    }

    /**
     * @return 实际帧时长（毫秒，保留小数）
     */
    public double frameDurationMillis() {
        return frameDurationMs;
    }

    /**
     * @return 帧时长（毫秒，四舍五入取整）
     */
    public int frameDurationMs() {
        return (int) Math.round(frameDurationMs);
    }

    @Override
    public int frameBytes() {
        return frameBytes;
    }

    @Override
    public int sampleRate() {
        return sampleRate;
    }

    @Override
    public int channels() {
        return channels;
    }

    /** Ogg 封装应使用的 pre-skip（48kHz 采样点计），来自 libopus OPUS_GET_LOOKAHEAD 并按 48k 折算。 */
    public int lookahead48k() {
        return (int) Math.round(lookaheadSamples * (48000.0 / sampleRate));
    }

    /**
     * @return libopus lookahead（输入采样率时间基采样点）；Ogg 封装建议改用 48k 折算值 {@link #lookahead48k()}
     */
    public int lookaheadInputSamples() {
        return lookaheadSamples;
    }

    /**
     * 编码恰好一帧 PCM16 LE 字节。
     *
     * @param pcm16Le 长度必须精确等于 {@link #frameBytes()} 的 PCM16 小端字节
     * @return Opus 包字节
     * @throws IllegalArgumentException 长度不等于单帧字节数时
     * @throws IllegalStateException 已关闭时
     */
    public byte[] encodeFrame(byte[] pcm16Le) {
        Objects.requireNonNull(pcm16Le, "pcm16Le");
        if (pcm16Le.length != frameBytes) {
            throw new IllegalArgumentException(
                    "Opus 单帧需精确 " + frameBytes + " 字节，实际 " + pcm16Le.length);
        }
        return encodeShorts(Pcm16.toShorts(pcm16Le));
    }

    /**
     * 编码一段 PCM16 采样为单个 Opus 包。
     *
     * @param pcm PCM16 采样数组（长度须为声道数整数倍且帧长合法）
     * @return Opus 包字节
     */
    public byte[] encodeShorts(short[] pcm) {
        return encodeShortsRange(pcm, 0, pcm.length);
    }

    /**
     * 编码指定范围的 PCM16 采样为单个 Opus 包。
     *
     * @param pcm 采样数组
     * @param offset 起始采样下标
     * @param samples 采样个数（须为声道数整数倍且帧长合法）
     * @return Opus 包字节
     * @throws IllegalArgumentException 范围越界或采样数非法时
     * @throws IllegalStateException 已关闭时
     */
    public synchronized byte[] encodeShortsRange(short[] pcm, int offset, int samples) {
        checkOpen();
        if (offset < 0
                || samples <= 0
                || offset + samples > pcm.length
                || samples % channels != 0) {
            throw new IllegalArgumentException("invalid pcm range");
        }
        short[] input =
                (offset == 0 && samples == pcm.length)
                        ? pcm
                        : Arrays.copyOfRange(pcm, offset, offset + samples);
        NativeAudio.check(
                TelaAudioLibrary.ta_encode_packet(
                        handle, input, samples, outBuf, outBuf.length, outBytes),
                handle,
                "ta_encode_packet(opus)");
        return Arrays.copyOf(outBuf, outBytes.getValue());
    }

    /** 运行时修改目标码率（bps）。 */
    public synchronized void setBitrate(int bps) {
        checkOpen();
        NativeAudio.setInt(handle, TelaAudioLibrary.TA_PARAM_BITRATE, bps);
    }

    /**
     * @return 当前目标码率（bps）
     */
    public synchronized int bitrate() {
        checkOpen();
        return NativeAudio.getInt(handle, TelaAudioLibrary.TA_PARAM_BITRATE);
    }

    @Override
    public Flow.Publisher<byte[]> encode(Flow.Publisher<byte[]> pcm16Frames) {
        Objects.requireNonNull(pcm16Frames, "pcm16Frames");
        return subscriber ->
                pcm16Frames.subscribe(
                        new ReframingSubscriber(frameBytes, this::encodeFrame, subscriber));
    }

    private void checkOpen() {
        if (handle == null) throw new IllegalStateException("OpusEncoder 已关闭");
    }

    @Override
    public String name() {
        return "native-opus-encoder";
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
