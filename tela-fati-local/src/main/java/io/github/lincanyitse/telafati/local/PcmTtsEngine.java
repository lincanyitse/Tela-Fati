package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.codec.AudioResampler;
import io.github.lincanyitse.telafati.codec.Mp3Decoder;
import io.github.lincanyitse.telafati.codec.ResampleBackend;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * TTS PCM 适配器（造轮子桥接）：把任意输出 MP3 的 TTS（如 EdgeTtsEngine）包装成输出 单声道 PCM16 的流式 TTS——底层用自研 C wrapper 的
 * minimp3 流式解码 MP3，再用 libsoxr 重采样到目标采样率。
 *
 * <p>同时支持 PCM TTS 输出到不同采样率的转换（例如把 44.1kHz vits PCM 转为 24kHz PCM）。
 * 每次订阅独立创建解码器与重采样器实例，流关闭后自动释放，支持中途取消。
 */
public final class PcmTtsEngine implements StreamingTtsEngine {

    private final StreamingTtsEngine delegate;
    private final int targetSampleRate;
    private final boolean mp3Input;

    /**
     * 包装为 24kHz 单声道 PCM16 输出。
     *
     * @param delegate 底层 TTS 引擎（MP3 或 PCM 输出均可）
     */
    public PcmTtsEngine(StreamingTtsEngine delegate) {
        this(delegate, 24000);
    }

    /**
     * 包装为指定采样率的单声道 PCM16 输出；底层输出为 MP3 时自动解码， 采样率不符时自动重采样。
     *
     * @param delegate 底层 TTS 引擎
     * @param targetSampleRate 目标采样率（Hz，必须为正）
     * @throws IllegalArgumentException 目标采样率非正时
     */
    public PcmTtsEngine(StreamingTtsEngine delegate, int targetSampleRate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        if (targetSampleRate <= 0)
            throw new IllegalArgumentException("targetSampleRate must be positive");
        this.targetSampleRate = targetSampleRate;
        this.mp3Input = "mp3".equalsIgnoreCase(delegate.outputEncoding());
    }

    /**
     * 确保 TTS 输出为指定采样率的单声道 PCM16：若底层 TTS 已经是 {@code pcm16} 且采样率一致则原样返回， 否则包装一层 {@link PcmTtsEngine}
     * 做解码与重采样。
     */
    public static StreamingTtsEngine ensurePcm(StreamingTtsEngine delegate, int targetSampleRate) {
        Objects.requireNonNull(delegate, "delegate");
        return "pcm16".equalsIgnoreCase(delegate.outputEncoding())
                        && delegate.outputSampleRate() == targetSampleRate
                ? delegate
                : new PcmTtsEngine(delegate, targetSampleRate);
    }

    /**
     * @return 被包装的底层 TTS 引擎
     */
    public StreamingTtsEngine delegate() {
        return delegate;
    }

    @Override
    public Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options) {
        Objects.requireNonNull(text, "text");
        Flow.Publisher<byte[]> upstream = delegate.synthesizeStream(text, options);
        return subscriber -> upstream.subscribe(new PcmConvertingSubscriber(subscriber));
    }

    private final class PcmConvertingSubscriber implements Flow.Subscriber<byte[]> {
        private final Flow.Subscriber<? super byte[]> downstream;
        private Flow.Subscription upstreamSub;
        private Mp3Decoder mp3Decoder;
        private AudioResampler resampler;
        private boolean done;

        PcmConvertingSubscriber(Flow.Subscriber<? super byte[]> downstream) {
            this.downstream = downstream;
            if (mp3Input) mp3Decoder = new Mp3Decoder();
        }

        @Override
        public synchronized void onSubscribe(Flow.Subscription subscription) {
            if (done) {
                subscription.cancel();
                return;
            }
            this.upstreamSub = subscription;
            downstream.onSubscribe(
                    new Flow.Subscription() {
                        @Override
                        public void request(long n) {
                            subscription.request(n);
                        }

                        @Override
                        public void cancel() {
                            PcmConvertingSubscriber.this.cancel();
                        }
                    });
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public synchronized void onNext(byte[] chunk) {
            if (done || chunk == null || chunk.length == 0) return;
            try {
                if (mp3Input) {
                    byte[] pcm = mp3Decoder.decode(chunk);
                    if (pcm.length > 0) {
                        int sr = mp3Decoder.sampleRate();
                        int ch = mp3Decoder.channels();
                        emitConverted(pcm, sr, ch);
                    }
                } else {
                    emitConverted(chunk, delegate.outputSampleRate(), delegate.outputChannels());
                }
            } catch (Throwable t) {
                onError(t);
            }
        }

        private void emitConverted(byte[] pcm, int srcRate, int srcChannels) {
            byte[] mono = srcChannels == 1 ? pcm : Pcm16.downmixToMono(pcm, srcChannels);
            if (srcRate == targetSampleRate) {
                downstream.onNext(mono);
                return;
            }
            if (resampler == null || resampler.inRate() != srcRate) {
                if (resampler != null) {
                    byte[] tail = resampler.flush();
                    if (tail.length > 0) downstream.onNext(tail);
                    resampler.close();
                }
                resampler =
                        new AudioResampler(srcRate, targetSampleRate, 1, ResampleBackend.AUTO, -1);
            }
            byte[] out = resampler.process(mono);
            if (out.length > 0) downstream.onNext(out);
        }

        @Override
        public synchronized void onError(Throwable throwable) {
            if (done) return;
            done = true;
            releaseResources();
            downstream.onError(throwable);
        }

        @Override
        public synchronized void onComplete() {
            if (done) return;
            try {
                if (mp3Decoder != null) {
                    byte[] tail = mp3Decoder.finish();
                    if (tail.length > 0) {
                        emitConverted(tail, mp3Decoder.sampleRate(), mp3Decoder.channels());
                    }
                }
                if (resampler != null) {
                    byte[] flushed = resampler.flush();
                    if (flushed.length > 0) downstream.onNext(flushed);
                }
                done = true;
                releaseResources();
                downstream.onComplete();
            } catch (Throwable t) {
                onError(t);
            }
        }

        private synchronized void cancel() {
            if (done) return;
            done = true;
            if (upstreamSub != null) upstreamSub.cancel();
            releaseResources();
        }

        private void releaseResources() {
            if (mp3Decoder != null) {
                try {
                    mp3Decoder.close();
                } catch (Throwable ignored) {
                }
                mp3Decoder = null;
            }
            if (resampler != null) {
                try {
                    resampler.close();
                } catch (Throwable ignored) {
                }
                resampler = null;
            }
        }
    }

    @Override
    public String outputEncoding() {
        return "pcm16";
    }

    @Override
    public int outputSampleRate() {
        return targetSampleRate;
    }

    @Override
    public int outputChannels() {
        return 1;
    }

    @Override
    public String name() {
        return "pcm-adapter(" + delegate.name() + ")";
    }

    @Override
    public boolean isRunning() {
        return delegate.isRunning();
    }

    /** 关闭本适配器并连带关闭底层 delegate 引擎。 */
    @Override
    public void close() {
        delegate.close();
    }
}
