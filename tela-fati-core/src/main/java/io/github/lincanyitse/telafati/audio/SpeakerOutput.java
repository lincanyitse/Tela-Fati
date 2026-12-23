package io.github.lincanyitse.telafati.audio;

import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;

/** 扬声器播放（javax.sound）：支持一次性播放、流式块写入、可打断（打断后可再次 startStreaming 复用）。 */
public final class SpeakerOutput implements AutoCloseable {

    private final SourceDataLine line;
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private volatile boolean closed;

    /**
     * 打开单声道扬声器播放，采样率由参数指定。
     *
     * @param sampleRate 采样率（Hz）
     * @return 播放实例
     * @throws IllegalStateException 系统不支持该格式或扬声器不可用时抛出
     */
    public static SpeakerOutput open(int sampleRate) {
        return open(sampleRate, 1);
    }

    /**
     * 打开指定声道数的扬声器播放，格式为 16bit 有符号小端 PCM。
     *
     * @param sampleRate 采样率（Hz）
     * @param channels 声道数（1 为单声道）
     * @return 播放实例
     * @throws IllegalStateException 系统不支持该格式或扬声器不可用时抛出
     */
    public static SpeakerOutput open(int sampleRate, int channels) {
        AudioFormat format = new AudioFormat(sampleRate, 16, channels, true, false);
        DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
        if (!AudioSystem.isLineSupported(info)) {
            throw new IllegalStateException(
                    "系统不支持 " + sampleRate + "Hz 16bit " + channels + "ch 播放");
        }
        try {
            SourceDataLine line = (SourceDataLine) AudioSystem.getLine(info);
            line.open(format, Math.max(sampleRate * channels * 2, 8192));
            return new SpeakerOutput(line);
        } catch (LineUnavailableException e) {
            throw new IllegalStateException("扬声器不可用: " + e.getMessage(), e);
        }
    }

    private SpeakerOutput(SourceDataLine line) {
        this.line = line;
    }

    /**
     * 一次性播放整段 PCM，阻塞至播放完成。
     *
     * @param pcm 16bit 有符号小端 PCM 数据
     * @throws PlaybackStoppedException 播放过程中被 {@link #stopPlayback()} 打断时抛出
     * @throws IllegalStateException 已关闭时抛出
     */
    public synchronized void play(byte[] pcm) {
        checkOpen();
        stopped.set(false);
        line.start();
        writeFully(pcm);
        line.drain();
        if (stopped.get()) throw new PlaybackStoppedException();
    }

    /**
     * 开始流式播放：开启底层音频线，之后通过 {@link #writeChunk(byte[])} 写入音频块。 被打断（{@link
     * #stopPlayback()}）后可再次调用本方法复用同一实例。
     *
     * @throws IllegalStateException 已关闭时抛出
     */
    public void startStreaming() {
        checkOpen();
        stopped.set(false);
        line.start();
    }

    /**
     * 向音频线写入一块 PCM 数据（需先 {@link #startStreaming()}）。 已停止或已关闭时静默忽略，不打断当前播放。
     *
     * @param pcm 16bit 有符号小端 PCM 数据块
     */
    public void writeChunk(byte[] pcm) {
        if (!closed && !stopped.get()) {
            writeFully(pcm);
        }
    }

    private void writeFully(byte[] pcm) {
        int off = 0;
        while (off < pcm.length && !stopped.get() && !closed) {
            int written = line.write(pcm, off, pcm.length - off);
            if (written <= 0) break;
            off += written;
        }
        if (stopped.get() && off < pcm.length) {
            throw new PlaybackStoppedException();
        }
    }

    /** 结束流式播放：等待已写入的音频全部播完（drain）。 */
    public void finishStreaming() {
        if (!closed && !stopped.get()) line.drain();
    }

    /** 立即打断当前播放：停止并清空音频线缓冲区；之后可再次 {@link #startStreaming()} 复用。 */
    public void stopPlayback() {
        stopped.set(true);
        if (!closed) {
            line.stop();
            line.flush();
        }
    }

    /**
     * 订阅音频块流并完整播放，阻塞至流结束（onComplete）或被打断。 播放期间收到 {@code stopPlayback()} 会立即抛出 {@link
     * PlaybackStoppedException}。
     *
     * @param audioStream PCM16 音频块发布者
     * @throws PlaybackStoppedException 播放被打断时抛出
     * @throws java.util.concurrent.CompletionException 上游流 onError 或等待中断时抛出
     */
    public void play(Flow.Publisher<byte[]> audioStream) {
        Objects.requireNonNull(audioStream, "audioStream");
        checkOpen();
        stopped.set(false);
        line.start();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        audioStream.subscribe(
                new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(byte[] item) {
                        if (!stopped.get()) writeChunk(item);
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
        if (interrupted) Thread.currentThread().interrupt();
        if (stopped.get()) throw new PlaybackStoppedException();
        line.drain();
        if (error.get() != null)
            throw new CompletionException("audio playback failed", error.get());
    }

    private synchronized void checkOpen() {
        if (closed) throw new IllegalStateException("SpeakerOutput closed");
    }

    /** 释放底层音频线并停止播放，幂等；关闭后所有播放方法抛出 {@code IllegalStateException}。 */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        stopped.set(true);
        line.stop();
        line.flush();
        line.close();
    }

    /** 播放被 {@link SpeakerOutput#stopPlayback()} 打断时抛出的运行时异常。 */
    public static final class PlaybackStoppedException extends RuntimeException {
        public PlaybackStoppedException() {
            super("播放被打断");
        }
    }
}
