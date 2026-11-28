package io.github.lincanyitse.telafati.audio;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 扬声器输出：把 PCM16 单声道音频流写入 {@link SourceDataLine} 边收边播。
 * 按入参采样率打开线路（不同 TTS 引擎输出采样率可能不同，如 sherpa vits 为 44100）。
 */
public final class SpeakerOutput implements AutoCloseable {

    private final SourceDataLine line;
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    /**
     * 打开默认输出设备。
     *
     * @param sampleRate 播放采样率（Hz）
     * @throws IllegalStateException 无可用输出设备或线路被占用
     */
    public static SpeakerOutput open(int sampleRate) {
        AudioFormat format = new AudioFormat(sampleRate, 16, 1, true, false);
        DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
        if (!AudioSystem.isLineSupported(info)) {
            throw new IllegalStateException("系统不支持 " + sampleRate + "Hz 16bit 单声道播放");
        }
        try {
            SourceDataLine line = (SourceDataLine) AudioSystem.getLine(info);
            line.open(format);
            return new SpeakerOutput(line);
        } catch (LineUnavailableException e) {
            throw new IllegalStateException("扬声器不可用（可能被其他应用占用）", e);
        }
    }

    private SpeakerOutput(SourceDataLine line) {
        this.line = line;
    }

    /** 播放完整音频块并阻塞到播完。 */
    public void play(byte[] pcm) {
        line.start();
        line.write(pcm, 0, pcm.length);
        line.drain();
    }

    /** 流式播放：开始（之后用 {@link #writeChunk} 逐块写入）。 */
    public void startStreaming() {
        stopped.set(false);
        line.start();
    }

    /** 流式播放：写入一块（缓冲区满时阻塞，天然形成播放节奏）。 */
    public void writeChunk(byte[] pcm) {
        if (!stopped.get()) {
            line.write(pcm, 0, pcm.length);
        }
    }

    /** 流式播放：排空缓冲区。 */
    public void finishStreaming() {
        line.drain();
    }

    /**
     * 打断播放：停线并丢弃缓冲。阻塞中的 write 会提前返回；
     * 之后可再次 {@link #startStreaming} 复用本输出。
     */
    public void stopPlayback() {
        stopped.set(true);
        line.stop();
        line.flush();
    }

    /** 播放被 {@link #stopPlayback} 打断时由阻塞式 play 抛出。 */
    public static final class PlaybackStoppedException extends RuntimeException {
        public PlaybackStoppedException() {
            super("播放被打断");
        }
    }

    /** 订阅音频块流，边接收边播放，阻塞到播完。 */
    public void play(Flow.Publisher<byte[]> audioStream) {
        line.start();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        audioStream.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(byte[] item) {
                line.write(item, 0, item.length);
            }

            @Override
            public void onError(Throwable throwable) {
                error.set(throwable);
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        });
        boolean interrupted = false;
        while (true) {
            try {
                done.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        line.drain();
        Throwable failure = error.get();
        if (failure != null) {
            throw new CompletionException("audio stream failed", failure);
        }
    }

    @Override
    public void close() {
        line.stop();
        line.close();
    }
}
