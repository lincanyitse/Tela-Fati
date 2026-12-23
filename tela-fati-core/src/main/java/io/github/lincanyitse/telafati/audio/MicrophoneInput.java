package io.github.lincanyitse.telafati.audio;

import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.TargetDataLine;

/**
 * 麦克风采集（javax.sound）：输出 20ms 帧 PCM16 小端。采集由硬件时钟驱动（推送模式）。 每次订阅启动独立守护线程，同一实例建议单订阅；{@link #close()}
 * 释放底层音频线。
 */
public final class MicrophoneInput implements Flow.Publisher<byte[]>, AutoCloseable {

    private final TargetDataLine line;
    private final int frameBytes;
    private volatile boolean running = true;
    private volatile CaptureThread activeThread;

    /**
     * 打开单声道麦克风采集，采样率由参数指定。
     *
     * @param sampleRate 采样率（Hz），常用 16000
     * @return 采集实例
     * @throws IllegalStateException 系统不支持该格式或无可用麦克风时抛出
     */
    public static MicrophoneInput open(int sampleRate) {
        return open(sampleRate, 1);
    }

    /**
     * 打开指定声道数的麦克风采集，输出 16bit 有符号小端 PCM。
     *
     * @param sampleRate 采样率（Hz），常用 16000
     * @param channels 声道数（1 为单声道）
     * @return 采集实例
     * @throws IllegalStateException 系统不支持该格式或无可用麦克风（可能被占用）时抛出
     */
    public static MicrophoneInput open(int sampleRate, int channels) {
        AudioFormat format = new AudioFormat(sampleRate, 16, channels, true, false);
        DataLine.Info info = new DataLine.Info(TargetDataLine.class, format);
        if (!AudioSystem.isLineSupported(info)) {
            throw new IllegalStateException(
                    "系统不支持 " + sampleRate + "Hz 16bit " + channels + "ch 采集，或无可用麦克风");
        }
        try {
            TargetDataLine line = (TargetDataLine) AudioSystem.getLine(info);
            line.open(format, sampleRate * channels * 2);
            return new MicrophoneInput(line, sampleRate, channels);
        } catch (LineUnavailableException e) {
            throw new IllegalStateException("麦克风不可用（可能被占用）: " + e.getMessage(), e);
        }
    }

    private MicrophoneInput(TargetDataLine line, int sampleRate, int channels) {
        this.line = line;
        this.frameBytes = PcmFrames.frameBytes(sampleRate, channels, 20);
    }

    /**
     * 采集线程每次推送的帧字节数（20ms 帧，按构造时的采样率与声道数计算）。
     *
     * @return 单帧字节数
     */
    public int frameBytes() {
        return frameBytes;
    }

    /**
     * 订阅后启动独立守护线程开始采集推送；重复订阅会替换活动线程，同一实例建议单订阅。
     *
     * @param subscriber 下游订阅者
     */
    @Override
    public void subscribe(Flow.Subscriber<? super byte[]> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber");
        CaptureThread capture = new CaptureThread(subscriber);
        synchronized (this) {
            if (!running) {
                subscriber.onSubscribe(noopSubscription());
                subscriber.onError(new IllegalStateException("MicrophoneInput 已关闭"));
                return;
            }
            activeThread = capture;
        }
        subscriber.onSubscribe(capture);
        capture.start();
    }

    @Override
    public synchronized void close() {
        if (!running) return;
        running = false;
        CaptureThread t = activeThread;
        if (t != null) t.cancelled.set(true);
        try {
            line.stop();
        } catch (Throwable ignored) {
        }
        try {
            line.flush();
        } catch (Throwable ignored) {
        }
        line.close();
    }

    private static Flow.Subscription noopSubscription() {
        return new Flow.Subscription() {
            @Override
            public void request(long n) {}

            @Override
            public void cancel() {}
        };
    }

    private final class CaptureThread extends Thread implements Flow.Subscription {
        private final Flow.Subscriber<? super byte[]> downstream;
        final AtomicBoolean cancelled = new AtomicBoolean(false);

        CaptureThread(Flow.Subscriber<? super byte[]> downstream) {
            super("tela-mic-capture");
            setDaemon(true);
            this.downstream = downstream;
        }

        @Override
        public void run() {
            byte[] buffer = new byte[frameBytes];
            try {
                line.start();
                while (running && !cancelled.get()) {
                    int read = line.read(buffer, 0, buffer.length);
                    if (read <= 0) continue;
                    byte[] chunk = new byte[read];
                    System.arraycopy(buffer, 0, chunk, 0, read);
                    downstream.onNext(chunk);
                }
                if (!cancelled.get()) downstream.onComplete();
            } catch (Throwable t) {
                if (running && !cancelled.get()) downstream.onError(t);
            }
        }

        @Override
        public void request(long n) {
            /* hardware clock driven */
        }

        @Override
        public void cancel() {
            cancelled.set(true);
            line.stop();
        }
    }
}
