package io.github.lincanyitse.telafati.codec;

import club.minnced.opus.util.OpusLibrary;
import com.sun.jna.ptr.PointerByReference;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import tomp2p.opuswrapper.Opus;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * Opus 编码器（libopus，经 opus-java JNA 封装；native 随 opus-java-natives 自动加载）。
 * 输入 20ms PCM16 帧，输出 Opus 包。单线程使用。
 */
public final class OpusEncoder implements AudioEncoder {

    static {
        try {
            OpusLibrary.loadFromJar();
        } catch (IOException e) {
            throw new ExceptionInInitializerError("加载 libopus native 失败: " + e.getMessage());
        }
    }

    private static final int MAX_PACKET_BYTES = 4000;

    private final PointerByReference handle;
    private final int sampleRate;
    private final int channels;
    private final int frameSize;
    private final ShortBuffer pcmBuffer;
    private final ByteBuffer packetBuffer;
    private volatile boolean running = true;

    /**
     * 20ms 帧（默认）。
     *
     * @param sampleRate 采样率（Opus 支持 8000/12000/16000/24000/48000）
     * @param channels   声道数（1 或 2）
     * @param bitrate    目标码率（bps，语音建议 24000–48000）
     */
    public OpusEncoder(int sampleRate, int channels, int bitrate) {
        this(sampleRate, channels, bitrate, 20);
    }

    /**
     * @param frameDurationMs 帧时长（毫秒），Opus 合法值 2.5/5/10/20/40/60/80/100/120
     *                        的整数毫秒（如 xiaozhi 设备用 60ms）
     */
    public OpusEncoder(int sampleRate, int channels, int bitrate, int frameDurationMs) {
        if (frameDurationMs <= 0 || frameDurationMs > 120) {
            throw new IllegalArgumentException("frameDurationMs 需在 1–120 之间: " + frameDurationMs);
        }
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.frameSize = sampleRate * frameDurationMs / 1000;
        IntBuffer error = IntBuffer.allocate(1);
        this.handle = Opus.INSTANCE.opus_encoder_create(
                sampleRate, channels, Opus.OPUS_APPLICATION_VOIP, error);
        if (error.get(0) != Opus.OPUS_OK) {
            throw new IllegalStateException("opus_encoder_create 失败: " + error.get(0));
        }
        Opus.INSTANCE.opus_encoder_ctl(handle, Opus.OPUS_SET_BITRATE_REQUEST, bitrate);
        this.pcmBuffer = ByteBuffer.allocateDirect(frameSize * channels * 2)
                .order(java.nio.ByteOrder.nativeOrder()).asShortBuffer();
        this.packetBuffer = ByteBuffer.allocateDirect(MAX_PACKET_BYTES);
    }

    /** 单帧字节数（帧时长 × 采样率 × 声道 × 2）。 */
    public int frameBytes() {
        return frameSize * channels * 2;
    }

    /** 帧时长（毫秒）。 */
    public int frameDurationMs() {
        return frameSize * 1000 / sampleRate;
    }

    @Override
    public Flow.Publisher<byte[]> encode(Flow.Publisher<byte[]> pcm16Frames) {
        Objects.requireNonNull(pcm16Frames, "pcm16Frames must not be null");
        return subscriber -> pcm16Frames.subscribe(new Flow.Subscriber<>() {
            private byte[] pending = new byte[0];

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscriber.onSubscribe(subscription);
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(byte[] frame) {
                byte[] merged = pending.length == 0 ? frame : PcmFrames.concat(pending, frame);
                int offset = 0;
                while (merged.length - offset >= frameBytes()) {
                    subscriber.onNext(encodeFrame(Arrays.copyOfRange(merged, offset, offset + frameBytes())));
                    offset += frameBytes();
                }
                pending = Arrays.copyOfRange(merged, offset, merged.length);
            }

            @Override
            public void onError(Throwable throwable) {
                subscriber.onError(throwable);
            }

            @Override
            public void onComplete() {
                if (pending.length >= 2) {
                    byte[] padded = Arrays.copyOf(pending, frameBytes());
                    subscriber.onNext(encodeFrame(padded));
                }
                subscriber.onComplete();
            }
        });
    }

    /** 编码单帧;libopus 句柄不可并发使用(打断/多回答场景下调用方可能多线程),故串行化。 */
    private synchronized byte[] encodeFrame(byte[] pcm16Le) {
        // 复用 direct 缓冲:下行每 60ms 一帧,热路径避免每次分配
        ShortBuffer pcm = pcmBuffer;
        pcm.clear();
        for (int i = 0; i < frameSize * channels; i++) {
            pcm.put((short) ((pcm16Le[i * 2] & 0xFF) | (pcm16Le[i * 2 + 1] << 8)));
        }
        pcm.flip();
        ByteBuffer packet = packetBuffer;
        packet.clear();
        int written = Opus.INSTANCE.opus_encode(handle, pcm, frameSize, packet, MAX_PACKET_BYTES);
        if (written < 0) {
            throw new IllegalStateException("opus_encode 失败: " + written);
        }
        // JNA 从地址 0 写入，position 未动，勿 flip
        byte[] out = new byte[written];
        packet.get(out);
        return out;
    }

    @Override
    public String name() {
        return "opus-encoder";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            Opus.INSTANCE.opus_encoder_destroy(handle);
        }
    }
}
