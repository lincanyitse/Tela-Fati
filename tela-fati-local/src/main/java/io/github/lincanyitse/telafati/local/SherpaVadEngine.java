package io.github.lincanyitse.telafati.local;

import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.VadEvent;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * 基于 sherpa-onnx Silero VAD 的流式实现。
 * 音频按窗（默认 512 采样点）送入；检测到话语结束后发出一个 {@link SpeechSegment}。
 * 单订阅：同一实例同一时间只支持一个 detect 流。
 */
public final class SherpaVadEngine implements StreamingVadEngine {

    private final Vad vad;
    private final int sampleRate;
    private final int windowSize;
    private volatile boolean running = true;

    public SherpaVadEngine(String modelPath, int sampleRate) {
        this(modelPath, sampleRate, 512, 0.5f, 0.5f, 0.25f, 20f);
    }

    public SherpaVadEngine(String modelPath, int sampleRate, int windowSize,
                           float threshold, float minSilenceDuration,
                           float minSpeechDuration, float maxSpeechDuration) {
        this.sampleRate = sampleRate;
        this.windowSize = windowSize;
        SileroVadModelConfig silero = SileroVadModelConfig.builder()
                .setModel(Objects.requireNonNull(modelPath, "modelPath must not be null"))
                .setThreshold(threshold)
                .setMinSilenceDuration(minSilenceDuration)
                .setMinSpeechDuration(minSpeechDuration)
                .setWindowSize(windowSize)
                .setMaxSpeechDuration(maxSpeechDuration)
                .build();
        VadModelConfig config = VadModelConfig.builder()
                .setSileroVadModelConfig(silero)
                .setSampleRate(sampleRate)
                .setNumThreads(1)
                .setProvider("cpu")
                .build();
        this.vad = new Vad(config);
    }

    @Override
    public Flow.Publisher<SpeechSegment> detect(Flow.Publisher<byte[]> audioStream) {
        Objects.requireNonNull(audioStream, "audioStream must not be null");
        return subscriber -> audioStream.subscribe(new FrameSubscriber(subscriber));
    }

    @Override
    public Flow.Publisher<VadEvent> detectEvents(Flow.Publisher<byte[]> audioStream) {
        Objects.requireNonNull(audioStream, "audioStream must not be null");
        return subscriber -> audioStream.subscribe(new EventFrameSubscriber(subscriber));
    }

    @Override
    public int frameBytes() {
        return windowSize * 2;
    }

    @Override
    public String name() {
        return "sherpa-onnx-vad";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        running = false;
        vad.release();
    }

    private final class FrameSubscriber implements Flow.Subscriber<byte[]> {

        private final Flow.Subscriber<? super SpeechSegment> downstream;
        private byte[] pending = new byte[0];

        FrameSubscriber(Flow.Subscriber<? super SpeechSegment> downstream) {
            this.downstream = downstream;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            downstream.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long n) {
                    subscription.request(n);
                }

                @Override
                public void cancel() {
                    subscription.cancel();
                }
            });
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(byte[] frame) {
            byte[] merged = pending.length == 0 ? frame : concat(pending, frame);
            int windowBytes = frameBytes();
            int offset = 0;
            while (merged.length - offset >= windowBytes) {
                vad.acceptWaveform(Pcm16.toFloats(merged, offset, windowBytes));
                offset += windowBytes;
                drainReadySegments(downstream);
            }
            pending = Arrays.copyOfRange(merged, offset, merged.length);
        }

        @Override
        public void onError(Throwable throwable) {
            downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            if (pending.length >= 2) {
                vad.acceptWaveform(Pcm16.toFloats(pending));
            }
            vad.flush();
            drainReadySegments(downstream);
            downstream.onComplete();
        }

        private byte[] concat(byte[] a, byte[] b) {
            byte[] out = Arrays.copyOf(a, a.length + b.length);
            System.arraycopy(b, 0, out, a.length, b.length);
            return out;
        }
    }

    private void drainReadySegments(Flow.Subscriber<? super SpeechSegment> downstream) {
        while (!vad.empty()) {
            downstream.onNext(toSegment(vad.front()));
            vad.pop();
        }
    }

    private void drainEventSegments(Flow.Subscriber<? super VadEvent> downstream) {
        while (!vad.empty()) {
            downstream.onNext(VadEvent.segment(toSegment(vad.front())));
            vad.pop();
        }
    }

    private SpeechSegment toSegment(com.k2fsa.sherpa.onnx.SpeechSegment segment) {
        long startMs = segment.getStart() * 1000L / sampleRate;
        long endMs = startMs + segment.getSamples().length * 1000L / sampleRate;
        return new SpeechSegment(Pcm16.fromFloats(segment.getSamples()), sampleRate, startMs, endMs);
    }

    /** 事件流订阅者：字节缓冲 + 语音活动边缘检测 + 段事件。 */
    private final class EventFrameSubscriber implements Flow.Subscriber<byte[]> {

        private final Flow.Subscriber<? super VadEvent> downstream;
        private byte[] pending = new byte[0];
        private boolean speechActive;

        EventFrameSubscriber(Flow.Subscriber<? super VadEvent> downstream) {
            this.downstream = downstream;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            downstream.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long n) {
                    subscription.request(n);
                }

                @Override
                public void cancel() {
                    subscription.cancel();
                }
            });
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(byte[] frame) {
            byte[] merged = pending.length == 0 ? frame : concat(pending, frame);
            int windowBytes = frameBytes();
            int offset = 0;
            while (merged.length - offset >= windowBytes) {
                vad.acceptWaveform(Pcm16.toFloats(merged, offset, windowBytes));
                offset += windowBytes;
                boolean active = vad.isSpeechDetected();
                if (active && !speechActive) {
                    speechActive = true;
                    downstream.onNext(VadEvent.speechStart());
                } else if (!active && speechActive) {
                    speechActive = false;
                    downstream.onNext(VadEvent.speechEnd());
                }
                drainEventSegments(downstream);
            }
            pending = Arrays.copyOfRange(merged, offset, merged.length);
        }

        @Override
        public void onError(Throwable throwable) {
            downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            if (pending.length >= 2) {
                vad.acceptWaveform(Pcm16.toFloats(pending));
            }
            vad.flush();
            drainEventSegments(downstream);
            downstream.onComplete();
        }

        private byte[] concat(byte[] a, byte[] b) {
            byte[] out = Arrays.copyOf(a, a.length + b.length);
            System.arraycopy(b, 0, out, a.length, b.length);
            return out;
        }
    }
}
