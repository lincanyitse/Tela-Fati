package io.github.lincanyitse.telafati.codec;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.codec.nativeapi.NativeAudio;
import io.github.lincanyitse.telafati.codec.nativeapi.TelaAudioLibrary;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.Flow;

/** Opus 解码器：JNA Direct Mapping -> 自研 C wrapper（libopus）。 支持单包解码、丢包隐藏（PLC，指定毫秒补舒适噪声）与前向纠错（FEC）恢复。 */
public final class OpusDecoder implements AudioDecoder {

    private final int sampleRate;
    private final int channels;
    private final int plcDefaultSamplesPerCh;
    private final short[] outBuf;
    private final IntByReference outSamples = new IntByReference();
    private Pointer handle;

    /**
     * 创建 Opus 解码器，PLC 默认补偿时长 20ms。
     *
     * @param sampleRate 采样率，须为 8000/12000/16000/24000/48000 Hz
     * @param channels 声道数（1 或 2）
     */
    public OpusDecoder(int sampleRate, int channels) {
        this(sampleRate, channels, 20);
    }

    /**
     * 创建 Opus 解码器。
     *
     * @param sampleRate 采样率，须为 8000/12000/16000/24000/48000 Hz
     * @param channels 声道数（1 或 2）
     * @param plcDurationMs 丢包补偿（PLC）默认时长（毫秒）
     */
    public OpusDecoder(int sampleRate, int channels, int plcDurationMs) {
        OpusEncoder.validateRateAndChannels(sampleRate, channels);
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.plcDefaultSamplesPerCh = (int) Math.round(sampleRate * plcDurationMs / 1000.0);
        int maxPerCh = sampleRate * 120 / 1000;
        this.outBuf = new short[maxPerCh * channels];

        Pointer h =
                NativeAudio.createCodecHandle(
                        TelaAudioLibrary.TA_CODEC_OPUS, TelaAudioLibrary.TA_DIR_DECODE);
        try {
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_SAMPLE_RATE, sampleRate);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_CHANNELS, channels);
            NativeAudio.openHandle(h);
            this.handle = h;
        } catch (Throwable t) {
            TelaAudioLibrary.ta_destroy(h);
            throw t;
        }
    }

    /**
     * @return 解码输出采样率（Hz）
     */
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * @return 声道数（1 或 2）
     */
    public int channels() {
        return channels;
    }

    /**
     * 解码单个 Opus 包为 PCM16 LE 字节。
     *
     * @param packet Opus 包字节；空数组等价于按默认时长做 PLC 补偿
     * @return PCM16 小端字节
     */
    public byte[] decodePacket(byte[] packet) {
        return Pcm16.fromShorts(decodePacketToShorts(packet));
    }

    /**
     * 解码单个 Opus 包为 PCM16 采样数组；空包按默认 PLC 时长补偿。
     *
     * @param packet Opus 包字节
     * @return PCM16 采样数组
     * @throws IllegalStateException 已关闭时
     */
    public synchronized short[] decodePacketToShorts(byte[] packet) {
        checkOpen();
        Objects.requireNonNull(packet, "packet");
        if (packet.length == 0) return decodePlcToShorts(plcDefaultSamplesPerCh);
        NativeAudio.check(
                TelaAudioLibrary.ta_decode_packet(
                        handle, packet, packet.length, outBuf, outBuf.length, outSamples),
                handle,
                "ta_decode_packet(opus)");
        return Arrays.copyOf(outBuf, outSamples.getValue());
    }

    /** 丢包补偿（PLC）：按构造时 plcDurationMs（默认 20ms）生成补偿 PCM。 */
    public byte[] decodePlc() {
        return Pcm16.fromShorts(decodePlcToShorts(plcDefaultSamplesPerCh));
    }

    /**
     * 按指定时长做丢包补偿（PLC）。
     *
     * @param durationMs 补偿时长（毫秒）
     * @return PCM16 小端补偿音频
     */
    public byte[] decodePlc(int durationMs) {
        int perCh = (int) Math.round(sampleRate * durationMs / 1000.0);
        return Pcm16.fromShorts(decodePlcToShorts(perCh));
    }

    /**
     * 按每声道采样数做 PLC 补偿。
     *
     * @param samplesPerChannel 每声道采样数（2.5ms–120ms 范围）
     * @return PCM16 采样数组
     * @throws IllegalArgumentException 超出范围时
     * @throws IllegalStateException 已关闭时
     */
    public synchronized short[] decodePlcToShorts(int samplesPerChannel) {
        checkOpen();
        if (samplesPerChannel <= 0 || samplesPerChannel > sampleRate * 120 / 1000) {
            throw new IllegalArgumentException("PLC duration out of range (2.5ms..120ms)");
        }
        int capacity = samplesPerChannel * channels;
        NativeAudio.check(
                TelaAudioLibrary.ta_decode_packet(handle, null, 0, outBuf, capacity, outSamples),
                handle,
                "ta_decode_packet(opus PLC)");
        return Arrays.copyOf(outBuf, outSamples.getValue());
    }

    /** 前向纠错：用下一包恢复上一丢包（libopus FEC）；无法恢复时返回空 PCM。 */
    public synchronized byte[] decodeFec(byte[] nextPacket) {
        checkOpen();
        Objects.requireNonNull(nextPacket, "nextPacket");
        NativeAudio.check(
                TelaAudioLibrary.ta_decode_fec(
                        handle, nextPacket, nextPacket.length, outBuf, outBuf.length, outSamples),
                handle,
                "ta_decode_fec(opus)");
        return Pcm16.fromShorts(outBuf, 0, outSamples.getValue());
    }

    @Override
    public Flow.Publisher<byte[]> decode(Flow.Publisher<byte[]> packets) {
        return FlowPublishers.map(packets, this::decodePacket);
    }

    private void checkOpen() {
        if (handle == null) throw new IllegalStateException("OpusDecoder 已关闭");
    }

    @Override
    public String name() {
        return "native-opus-decoder";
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
