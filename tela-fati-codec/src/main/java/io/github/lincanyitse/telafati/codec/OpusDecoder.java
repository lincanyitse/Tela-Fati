package io.github.lincanyitse.telafati.codec;

import club.minnced.opus.util.OpusLibrary;
import com.sun.jna.ptr.PointerByReference;
import tomp2p.opuswrapper.Opus;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * Opus 解码器（libopus，经 opus-java JNA 封装）。输入 Opus 包，输出 PCM16 帧。单线程使用。
 */
public final class OpusDecoder implements AudioDecoder {

    static {
        try {
            OpusLibrary.loadFromJar();
        } catch (IOException e) {
            throw new ExceptionInInitializerError("加载 libopus native 失败: " + e.getMessage());
        }
    }

    /** 单个 Opus 包最大解码 120ms */
    private static final int MAX_FRAME_SAMPLES = 120 * 48;

    private final PointerByReference handle;
    private final ShortBuffer decodeBuffer;
    private volatile boolean running = true;

    /**
     * @param sampleRate 解码输出采样率（Opus 支持 8000/12000/16000/24000/48000）
     * @param channels   声道数（1 或 2）
     */
    public OpusDecoder(int sampleRate, int channels) {
        IntBuffer error = IntBuffer.allocate(1);
        this.handle = Opus.INSTANCE.opus_decoder_create(sampleRate, channels, error);
        if (error.get(0) != Opus.OPUS_OK) {
            throw new IllegalStateException("opus_decoder_create 失败: " + error.get(0));
        }
        // 单个 Opus 包最长 120ms;复用 direct 缓冲避免每帧分配
        this.decodeBuffer = ByteBuffer.allocateDirect(MAX_FRAME_SAMPLES * 2)
                .order(java.nio.ByteOrder.nativeOrder()).asShortBuffer();
    }

    @Override
    public Flow.Publisher<byte[]> decode(Flow.Publisher<byte[]> packets) {
        Objects.requireNonNull(packets, "packets must not be null");
        return subscriber -> packets.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscriber.onSubscribe(subscription);
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(byte[] packet) {
                subscriber.onNext(decodePacket(packet));
            }

            @Override
            public void onError(Throwable throwable) {
                subscriber.onError(throwable);
            }

            @Override
            public void onComplete() {
                subscriber.onComplete();
            }
        });
    }

    /** 解码单个 Opus 包为 PCM16（小端）。libopus 句柄不可并发使用，故串行化。 */
    public synchronized byte[] decodePacket(byte[] packet) {
        ShortBuffer out = decodeBuffer;
        out.clear();
        int samples = Opus.INSTANCE.opus_decode(handle, packet, packet.length, out, MAX_FRAME_SAMPLES, 0);
        if (samples < 0) {
            throw new IllegalStateException("opus_decode 失败: " + samples);
        }
        byte[] pcm = new byte[samples * 2];
        // JNA 从地址 0 写入，position 未动，勿 flip
        for (int i = 0; i < samples; i++) {
            short s = out.get();
            pcm[i * 2] = (byte) (s & 0xFF);
            pcm[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return pcm;
    }

    @Override
    public String name() {
        return "opus-decoder";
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
            Opus.INSTANCE.opus_decoder_destroy(handle);
        }
    }
}
