package io.github.lincanyitse.telafati.codec;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.codec.nativeapi.NativeAudio;
import io.github.lincanyitse.telafati.codec.nativeapi.TelaAudioLibrary;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * MP3 编码器：JNA Direct Mapping -> 自研 C wrapper（静态内嵌 libmp3lame）。 支持 CBR / VBR、LAME 输出端采样率转换、ID3v2
 * 头获取、任意分块 PCM 流式编码与 flush 尾部冲刷。
 */
public final class Mp3Encoder implements AudioEncoder {

    private final int sampleRate;
    private final int outSampleRate;
    private final int channels;
    private final int frameBytes;
    private Pointer handle;
    private boolean flushed;

    /**
     * 创建 MP3 编码器（默认 128kbps CBR，输出采样率等于输入采样率）。
     *
     * @param sampleRate 输入 PCM 采样率（Hz）
     * @param channels 声道数（1 或 2）
     * @param bitrateBps 目标码率（bps）
     * @throws AudioCodecException 当前 native 库未编译 MP3 编码支持时
     */
    public Mp3Encoder(int sampleRate, int channels, int bitrateBps) {
        this(builder(sampleRate, channels).bitrate(bitrateBps));
    }

    private Mp3Encoder(Builder b) {
        this.sampleRate = b.sampleRate;
        this.outSampleRate = b.outSampleRate > 0 ? b.outSampleRate : b.sampleRate;
        this.channels = b.channels;
        if (sampleRate <= 0 || outSampleRate <= 0)
            throw new IllegalArgumentException("sampleRate must be positive");
        if (channels != 1 && channels != 2)
            throw new IllegalArgumentException("channels must be 1 or 2");

        NativeAudio.ensureLoaded();
        if (TelaAudioLibrary.ta_has_codec(
                        TelaAudioLibrary.TA_CODEC_MP3, TelaAudioLibrary.TA_DIR_ENCODE)
                != 1) {
            throw new AudioCodecException(
                    TelaAudioLibrary.TA_ERR_NOT_SUPPORTED,
                    "当前 native 库未编译 MP3 编码（libmp3lame 未启用）；MP3 解码仍可用");
        }

        Pointer h =
                NativeAudio.createCodecHandle(
                        TelaAudioLibrary.TA_CODEC_MP3, TelaAudioLibrary.TA_DIR_ENCODE);
        try {
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_SAMPLE_RATE, b.sampleRate);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_CHANNELS, channels);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_OUT_SAMPLE_RATE, this.outSampleRate);
            if (b.bitrateBps > 0)
                NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_BITRATE, b.bitrateBps);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_VBR, b.vbr ? 1 : 0);
            if (b.vbrQuality >= 0)
                NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_VBR_QUALITY, b.vbrQuality);
            NativeAudio.openHandle(h);
            this.handle = h;
            this.frameBytes = NativeAudio.getInt(h, TelaAudioLibrary.TA_PARAM_FRAME_BYTES);
        } catch (Throwable t) {
            TelaAudioLibrary.ta_destroy(h);
            throw t;
        }
    }

    /**
     * 创建构建器（默认 128kbps CBR）。
     *
     * @param sampleRate 输入 PCM 采样率（Hz）
     * @param channels 声道数（1 或 2）
     * @return 构建器实例
     */
    public static Builder builder(int sampleRate, int channels) {
        return new Builder(sampleRate, channels);
    }

    /** {@link Mp3Encoder} 的构建器。 */
    public static final class Builder {
        private final int sampleRate;
        private final int channels;
        private int bitrateBps = 128000;
        private boolean vbr;
        private int vbrQuality = -1;
        private int outSampleRate;

        private Builder(int sampleRate, int channels) {
            this.sampleRate = sampleRate;
            this.channels = channels;
        }

        /** 设置目标码率（bps）。 */
        public Builder bitrate(int bps) {
            this.bitrateBps = bps;
            return this;
        }

        /** 开关 VBR（可变码率）。 */
        public Builder vbr(boolean enabled) {
            this.vbr = enabled;
            return this;
        }

        /** LAME VBR 质量 0（最佳）–9（最小）。 */
        public Builder vbrQuality(int q) {
            if (q < 0 || q > 9) throw new IllegalArgumentException("VBR q 需在 0–9: " + q);
            this.vbrQuality = q;
            this.vbr = true;
            return this;
        }

        /** 设置 LAME 输出端采样率（Hz，0 表示与输入一致）。 */
        public Builder outSampleRate(int rate) {
            this.outSampleRate = rate;
            return this;
        }

        /** 构建编码器实例。 */
        public Mp3Encoder build() {
            return new Mp3Encoder(this);
        }
    }

    /**
     * @return LAME 实际输出采样率（Hz）
     */
    public int outSampleRate() {
        return outSampleRate;
    }

    /**
     * @return 编码输出采样率（Hz，即 LAME 输出采样率）
     */
    @Override
    public int sampleRate() {
        return outSampleRate;
    }

    @Override
    public int channels() {
        return channels;
    }

    @Override
    public int frameBytes() {
        return frameBytes;
    }

    /** 编码任意长度的 PCM16 LE（字节数须为偶数）。LAME 内部有缓冲，单次返回 0 或更多 MP3 字节均属正常。 */
    public synchronized byte[] encode(byte[] pcm16Le) {
        checkState();
        if (flushed) throw new IllegalStateException("MP3 编码器已 flush，不能继续输入");
        Objects.requireNonNull(pcm16Le, "pcm16Le");
        if (pcm16Le.length == 0) return new byte[0];
        if ((pcm16Le.length & 1) != 0) throw new IllegalArgumentException("PCM16 字节数必须为偶数");
        short[] pcm = Pcm16.toShorts(pcm16Le);
        return encodeShorts(pcm);
    }

    /**
     * 编码一段 PCM16 采样（样本数须为声道数整数倍）。
     *
     * @param pcm PCM16 采样数组
     * @return 本次产出的 MP3 字节（可能为 0 长度）
     * @throws IllegalArgumentException 样本数非声道数整数倍时
     * @throws IllegalStateException 已 flush 或已关闭时
     */
    public synchronized byte[] encodeShorts(short[] pcm) {
        checkState();
        if (flushed) throw new IllegalStateException("MP3 编码器已 flush");
        if (pcm.length == 0) return new byte[0];
        if (pcm.length % channels != 0) throw new IllegalArgumentException("样本数须为声道数整数倍");
        int bound = TelaAudioLibrary.ta_encode_bound(handle, pcm.length);
        byte[] out = new byte[Math.max(8192, bound)];
        IntByReference outBytes = new IntByReference();
        NativeAudio.check(
                TelaAudioLibrary.ta_encode_stream(
                        handle, pcm, pcm.length, out, out.length, outBytes),
                handle,
                "ta_encode_stream(mp3)");
        return Arrays.copyOf(out, outBytes.getValue());
    }

    /** 冲刷 LAME 内部缓存并收尾比特流，返回最后的 MP3 字节。幂等。 */
    public synchronized byte[] flush() {
        checkState();
        if (flushed) return new byte[0];
        byte[] out = new byte[65536];
        IntByReference outBytes = new IntByReference();
        NativeAudio.check(
                TelaAudioLibrary.ta_flush_encoder(handle, out, out.length, outBytes),
                handle,
                "ta_flush_encoder(mp3)");
        flushed = true;
        return Arrays.copyOf(out, outBytes.getValue());
    }

    /** 可选 ID3v2 标签（写入 .mp3 文件起始位置；流式传输一般不需要）。 */
    public synchronized byte[] id3v2Header() {
        checkState();
        return NativeAudio.getData(handle, TelaAudioLibrary.TA_PARAM_HEADER_DATA);
    }

    /** 一次性 PCM -> MP3（不含 ID3 头，纯净帧流）。 */
    public static byte[] encodeAll(byte[] pcm16Le, int sampleRate, int channels, int bitrateBps) {
        try (Mp3Encoder enc = new Mp3Encoder(sampleRate, channels, bitrateBps)) {
            byte[] body = enc.encode(pcm16Le);
            byte[] tail = enc.flush();
            return tail.length == 0 ? body : PcmFrames.concat(body, tail);
        }
    }

    @Override
    public Flow.Publisher<byte[]> encode(Flow.Publisher<byte[]> pcm16Frames) {
        Objects.requireNonNull(pcm16Frames, "pcm16Frames");
        return subscriber -> {
            pcm16Frames.subscribe(
                    new Flow.Subscriber<>() {
                        private byte[] carry = new byte[0];
                        private boolean cancelled;

                        @Override
                        public void onSubscribe(Flow.Subscription subscription) {
                            subscriber.onSubscribe(subscription);
                            subscription.request(Long.MAX_VALUE);
                        }

                        @Override
                        public synchronized void onNext(byte[] chunk) {
                            if (cancelled || chunk == null || chunk.length == 0) return;
                            byte[] merged =
                                    carry.length == 0 ? chunk : PcmFrames.concat(carry, chunk);
                            int evenLen = merged.length - (merged.length % 2);
                            byte[] ready =
                                    evenLen > 0 ? Arrays.copyOf(merged, evenLen) : new byte[0];
                            carry =
                                    evenLen < merged.length
                                            ? new byte[] {merged[evenLen]}
                                            : new byte[0];
                            if (ready.length > 0) {
                                byte[] mp3 = encode(ready);
                                if (mp3.length > 0 && !cancelled) subscriber.onNext(mp3);
                            }
                        }

                        @Override
                        public synchronized void onError(Throwable throwable) {
                            if (cancelled) return;
                            cancelled = true;
                            subscriber.onError(throwable);
                        }

                        @Override
                        public synchronized void onComplete() {
                            if (cancelled) return;
                            cancelled = true;
                            try {
                                byte[] tail = flush();
                                if (tail.length > 0) subscriber.onNext(tail);
                                subscriber.onComplete();
                            } catch (Throwable t) {
                                subscriber.onError(t);
                            }
                        }
                    });
        };
    }

    private void checkState() {
        if (handle == null) throw new IllegalStateException("Mp3Encoder 已关闭");
    }

    @Override
    public String name() {
        return "native-mp3-encoder";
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
