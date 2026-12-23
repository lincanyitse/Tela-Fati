package io.github.lincanyitse.telafati.codec;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.codec.nativeapi.NativeAudio;
import io.github.lincanyitse.telafati.codec.nativeapi.TelaAudioLibrary;
import java.io.ByteArrayOutputStream;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * MP3 流式解码器：JNA Direct Mapping -> 自研 C wrapper（内嵌 minimp3，公有领域单头解码器，零外部依赖）。
 *
 * <p>替代原项目 jlayer：支持任意大小的网络分块输入（如 Edge TTS 24kHz MP3 WebSocket 分块）， 自动从 MP3 帧头识别采样率与声道数（读取 {@link
 * #sampleRate()} / {@link #channels()}）， C 内部 PCM FIFO 保证多帧产出绝不丢失。
 */
public final class Mp3Decoder implements AudioDecoder {

    private static final int DRAIN_SHORTS = 8192;

    private final short[] drainBuf = new short[DRAIN_SHORTS];
    private Pointer handle;
    private boolean hasOutput;
    private boolean finished;

    /** 创建 MP3 流式解码器；采样率与声道数在首个 MP3 帧解析后方可读。 */
    public Mp3Decoder() {
        this.handle =
                NativeAudio.createCodecHandle(
                        TelaAudioLibrary.TA_CODEC_MP3, TelaAudioLibrary.TA_DIR_DECODE);
        try {
            NativeAudio.openHandle(handle);
        } catch (Throwable t) {
            TelaAudioLibrary.ta_destroy(handle);
            handle = null;
            throw t;
        }
    }

    /** 喂入任意大小的 MP3 字节块，返回本次可解码出的全部 PCM16（LE）字节（可能为 0 长度）。 */
    public synchronized byte[] decode(byte[] mp3Chunk) {
        checkOpen();
        if (finished) throw new IllegalStateException("Mp3Decoder 已 finish，请 reset() 或新建实例");
        Objects.requireNonNull(mp3Chunk, "mp3Chunk");
        if (mp3Chunk.length == 0) return new byte[0];

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        IntByReference outN = new IntByReference();
        NativeAudio.check(
                TelaAudioLibrary.ta_decode_stream(
                        handle, mp3Chunk, mp3Chunk.length, drainBuf, drainBuf.length, outN),
                handle,
                "ta_decode_stream(mp3)");
        if (outN.getValue() > 0) {
            out.writeBytes(Pcm16.fromShorts(drainBuf, 0, outN.getValue()));
        }
        drainRest(out);
        byte[] pcm = out.toByteArray();
        if (pcm.length > 0) hasOutput = true;
        return pcm;
    }

    /** 结束输入，排空解码器内部剩余已解码 PCM。幂等。 */
    public synchronized byte[] finish() {
        checkOpen();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        drainRest(out);
        finished = true;
        byte[] pcm = out.toByteArray();
        if (pcm.length > 0) hasOutput = true;
        return pcm;
    }

    /** 重置解码器状态以处理下一条 MP3 流。 */
    public synchronized void reset() {
        checkOpen();
        TelaAudioLibrary.ta_reset(handle);
        finished = false;
        hasOutput = false;
    }

    /** 解码出的音频采样率（首个 MP3 帧解析后自动更新）。 */
    public int sampleRate() {
        checkOpen();
        return NativeAudio.getInt(handle, TelaAudioLibrary.TA_PARAM_SAMPLE_RATE);
    }

    /**
     * @return 解码出音频的采样率（同 {@link #sampleRate()}）
     */
    public int decodedSampleRate() {
        return sampleRate();
    }

    /** 解码出的声道数（首个 MP3 帧解析后自动更新，1 或 2）。 */
    public int channels() {
        checkOpen();
        return NativeAudio.getInt(handle, TelaAudioLibrary.TA_PARAM_CHANNELS);
    }

    /**
     * @return 解码出音频的声道数（同 {@link #channels()}）
     */
    public int decodedChannels() {
        return channels();
    }

    /** 是否已产出过解码音频（此时采样率/声道数反映真实流格式而非默认值）。 */
    public boolean hasOutput() {
        return hasOutput;
    }

    /** 一次性 MP3 字节 -> PCM16 + 采样率 + 声道数（替代原项目 examples 中的 jlayer Mp3Decoder）。 */
    public static PcmAudio decodeAll(byte[] mp3Bytes) {
        Objects.requireNonNull(mp3Bytes, "mp3Bytes");
        try (Mp3Decoder dec = new Mp3Decoder()) {
            byte[] body = dec.decode(mp3Bytes);
            byte[] tail = dec.finish();
            byte[] pcm = tail.length == 0 ? body : PcmFrames.concat(body, tail);
            if (pcm.length == 0) {
                throw new AudioCodecException(
                        TelaAudioLibrary.TA_ERR_DECODE_FAILED, "MP3 流中没有可解码的音频帧");
            }
            return new PcmAudio(pcm, dec.sampleRate(), dec.channels());
        }
    }

    private void drainRest(ByteArrayOutputStream out) {
        IntByReference n = new IntByReference();
        for (int guard = 0; guard < 10000; guard++) {
            NativeAudio.check(
                    TelaAudioLibrary.ta_read_pcm(handle, drainBuf, drainBuf.length, n),
                    handle,
                    "ta_read_pcm(mp3)");
            if (n.getValue() <= 0) break;
            out.writeBytes(Pcm16.fromShorts(drainBuf, 0, n.getValue()));
        }
    }

    private void checkOpen() {
        if (handle == null) throw new IllegalStateException("Mp3Decoder 已关闭");
    }

    @Override
    public Flow.Publisher<byte[]> decode(Flow.Publisher<byte[]> packets) {
        Objects.requireNonNull(packets, "packets");
        return subscriber ->
                packets.subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscriber.onSubscribe(subscription);
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(byte[] packet) {
                                byte[] pcm = decode(packet);
                                if (pcm.length > 0) subscriber.onNext(pcm);
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                subscriber.onError(throwable);
                            }

                            @Override
                            public void onComplete() {
                                byte[] tail = finish();
                                if (tail.length > 0) subscriber.onNext(tail);
                                subscriber.onComplete();
                            }
                        });
    }

    @Override
    public String name() {
        return "native-mp3-decoder";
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
