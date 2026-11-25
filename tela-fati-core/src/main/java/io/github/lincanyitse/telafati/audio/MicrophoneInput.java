package io.github.lincanyitse.telafati.audio;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.TargetDataLine;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 麦克风输入：按固定帧长从 {@link TargetDataLine} 读取 PCM16 单声道音频，
 * 以 {@link Flow.Publisher} 帧流形式输出。每次订阅启动一个 daemon 采集线程，
 * 同一实例同一时间只支持一个订阅。
 */
public final class MicrophoneInput implements Flow.Publisher<byte[]>, AutoCloseable {

    private final TargetDataLine line;
    private final int frameBytes;
    private volatile boolean running = true;

    /**
     * 打开默认麦克风。
     *
     * @param sampleRate 采样率（Hz），帧长固定 20ms
     * @throws IllegalStateException 无可用麦克风设备或线路被占用
     */
    public static MicrophoneInput open(int sampleRate) {
        AudioFormat format = new AudioFormat(sampleRate, 16, 1, true, false);
        DataLine.Info info = new DataLine.Info(TargetDataLine.class, format);
        if (!AudioSystem.isLineSupported(info)) {
            throw new IllegalStateException(
                    "系统不支持 " + sampleRate + "Hz 16bit 单声道采集，或没有可用麦克风");
        }
        try {
            TargetDataLine line = (TargetDataLine) AudioSystem.getLine(info);
            line.open(format, sampleRate * 2 * 10);
            return new MicrophoneInput(line, sampleRate);
        } catch (LineUnavailableException e) {
            throw new IllegalStateException("麦克风不可用（可能被其他应用占用）", e);
        }
    }

    private MicrophoneInput(TargetDataLine line, int sampleRate) {
        this.line = line;
        this.frameBytes = sampleRate * 20 / 1000 * 2;
    }

    /** 单帧字节数（20ms PCM16）。 */
    public int frameBytes() {
        return frameBytes;
    }

    @Override
    public void subscribe(Flow.Subscriber<? super byte[]> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber must not be null");
        if (!running) {
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long n) {
                }

                @Override
                public void cancel() {
                }
            });
            subscriber.onError(new IllegalStateException("MicrophoneInput 已关闭"));
            return;
        }
        CaptureThread capture = new CaptureThread(subscriber);
        subscriber.onSubscribe(capture);
        capture.start();
    }

    @Override
    public void close() {
        running = false;
        line.stop();
        line.close();
    }

    private final class CaptureThread extends Thread implements Flow.Subscription {

        private final Flow.Subscriber<? super byte[]> downstream;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        CaptureThread(Flow.Subscriber<? super byte[]> downstream) {
            super("tela-fati-microphone");
            this.downstream = downstream;
            setDaemon(true);
        }

        @Override
        public void run() {
            line.start();
            byte[] buffer = new byte[frameBytes];
            try {
                while (running && !cancelled.get()) {
                    int read = line.read(buffer, 0, buffer.length);
                    if (read <= 0) {
                        continue;
                    }
                    if (read == buffer.length) {
                        downstream.onNext(buffer.clone());
                    } else {
                        byte[] partial = new byte[read];
                        System.arraycopy(buffer, 0, partial, 0, read);
                        downstream.onNext(partial);
                    }
                }
                downstream.onComplete();
            } catch (Throwable t) {
                downstream.onError(t);
            }
        }

        @Override
        public void request(long n) {
            // 采集节奏由硬件驱动，忽略 demand
        }

        @Override
        public void cancel() {
            cancelled.set(true);
            line.stop();
        }
    }
}
