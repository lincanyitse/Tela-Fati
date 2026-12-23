package io.github.lincanyitse.telafati.codec;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.codec.nativeapi.NativeAudio;
import io.github.lincanyitse.telafati.codec.nativeapi.TelaAudioLibrary;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.util.Objects;
import java.util.concurrent.Flow;

/** Speex 解码器（NB 8k / WB 16k / UWB 32k，单声道）。 */
public final class SpeexDecoder implements AudioDecoder {

    private final int sampleRate;
    private final int frameSamples;
    private Pointer handle;
    private final short[] outBuf;

    /**
     * 创建 Speex 解码器（不带长度头剥离）。
     *
     * @param sampleRate 采样率，须为 8000/16000/32000 Hz
     */
    public SpeexDecoder(int sampleRate) {
        this(sampleRate, false, false);
    }

    /**
     * @param lengthHeader 输入带 1 字节长度头时剥离（仅当首字节等于剩余字节数时剥离，防止误删数据首字节）
     * @param autoStripLengthHeader 自动探测 1 字节长度头（同样按首字节 == 剩余长度校验后剥离）
     */
    public SpeexDecoder(int sampleRate, boolean lengthHeader, boolean autoStripLengthHeader) {
        SpeexEncoder.checkSampleRate(sampleRate);
        this.sampleRate = sampleRate;
        NativeAudio.ensureLoaded();
        Pointer h =
                NativeAudio.createCodecHandle(
                        TelaAudioLibrary.TA_CODEC_SPEEX, TelaAudioLibrary.TA_DIR_DECODE);
        try {
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_SAMPLE_RATE, sampleRate);
            NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_CHANNELS, 1);
            if (lengthHeader) {
                NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_STRIP_LENGTH_HEADER, 1);
            } else if (autoStripLengthHeader) {
                NativeAudio.setInt(h, TelaAudioLibrary.TA_PARAM_STRIP_LENGTH_HEADER, -1);
            }
            NativeAudio.openHandle(h);
            this.handle = h;
            this.frameSamples = NativeAudio.getInt(h, TelaAudioLibrary.TA_PARAM_FRAME_SIZE_SAMPLES);
            this.outBuf = new short[frameSamples * 2];
        } catch (Throwable t) {
            TelaAudioLibrary.ta_destroy(h);
            throw t;
        }
    }

    /**
     * @return 每帧采样数
     */
    public int frameSamples() {
        return frameSamples;
    }

    /**
     * @return 每帧 PCM 字节数（{@code frameSamples * 2}）
     */
    public int frameBytes() {
        return frameSamples * 2;
    }

    /**
     * 解码单个 Speex 包为 PCM16 LE 字节。
     *
     * @param packet Speex 包字节（构造时启用长度头剥离时含 1 字节长度头）
     * @return PCM16 小端字节
     * @throws IllegalStateException 已关闭时
     */
    public synchronized byte[] decodePacket(byte[] packet) {
        checkOpen();
        Objects.requireNonNull(packet, "packet");
        IntByReference outSamples = new IntByReference();
        NativeAudio.check(
                TelaAudioLibrary.ta_decode_packet(
                        handle, packet, packet.length, outBuf, outBuf.length, outSamples),
                handle,
                "ta_decode_packet(speex)");
        return Pcm16.fromShorts(outBuf, 0, outSamples.getValue());
    }

    @Override
    public Flow.Publisher<byte[]> decode(Flow.Publisher<byte[]> packets) {
        return FlowPublishers.map(packets, this::decodePacket);
    }

    private void checkOpen() {
        if (handle == null) throw new IllegalStateException("SpeexDecoder 已关闭");
    }

    @Override
    public String name() {
        return "native-speex-decoder";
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
