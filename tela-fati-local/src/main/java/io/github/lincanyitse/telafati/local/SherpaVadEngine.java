package io.github.lincanyitse.telafati.local;

import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.VadEvent;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;

/** 基于 sherpa-onnx Silero VAD 的流式实现。每次订阅创建独立 {@link Vad}，多路会话互不串音；引擎 {@link #close()} 释放仍存活的实例。 */
public final class SherpaVadEngine implements StreamingVadEngine {

    private final VadModelConfig config;
    private final int sampleRate;
    private final int windowSize;
    private final Set<VadSubscriber> activeSubscribers = ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建 Silero VAD（默认窗口 512、阈值 0.5、最短静音 0.5s、最短语音 0.25s、最长语音 20s）。
     *
     * @param modelPath Silero VAD 模型路径
     * @param sampleRate 音频采样率（Hz）
     */
    public SherpaVadEngine(String modelPath, int sampleRate) {
        this(modelPath, sampleRate, 512, 0.5f, 0.5f, 0.25f, 20f);
    }

    /**
     * 创建 Silero VAD。
     *
     * @param modelPath Silero VAD 模型路径
     * @param sampleRate 音频采样率（Hz）
     * @param windowSize 分析窗口（采样点数）
     * @param threshold 语音概率阈值（0–1）
     * @param minSilenceDuration 判为静音所需时长（秒）
     * @param minSpeechDuration 判为语音所需最短时长（秒）
     * @param maxSpeechDuration 单段语音最长时长（秒）
     */
    public SherpaVadEngine(
            String modelPath,
            int sampleRate,
            int windowSize,
            float threshold,
            float minSilenceDuration,
            float minSpeechDuration,
            float maxSpeechDuration) {
        this.sampleRate = sampleRate;
        this.windowSize = windowSize;
        SileroVadModelConfig silero =
                SileroVadModelConfig.builder()
                        .setModel(Objects.requireNonNull(modelPath, "modelPath"))
                        .setThreshold(threshold)
                        .setMinSilenceDuration(minSilenceDuration)
                        .setMinSpeechDuration(minSpeechDuration)
                        .setWindowSize(windowSize)
                        .setMaxSpeechDuration(maxSpeechDuration)
                        .build();
        this.config =
                VadModelConfig.builder()
                        .setSileroVadModelConfig(silero)
                        .setSampleRate(sampleRate)
                        .setNumThreads(1)
                        .setProvider("cpu")
                        .build();
    }

    @Override
    public Flow.Publisher<SpeechSegment> detect(Flow.Publisher<byte[]> audioStream) {
        Objects.requireNonNull(audioStream, "audioStream");
        return subscriber -> audioStream.subscribe(new VadSubscriber(subscriber, false));
    }

    @Override
    public Flow.Publisher<VadEvent> detectEvents(Flow.Publisher<byte[]> audioStream) {
        Objects.requireNonNull(audioStream, "audioStream");
        return subscriber -> audioStream.subscribe(new VadSubscriber(subscriber, true));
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
        List<VadSubscriber> snapshot;
        synchronized (this) {
            if (!running) return;
            running = false;
            snapshot = List.copyOf(activeSubscribers);
        }
        // 锁外按订阅者各自的 lock 释放：与在途 acceptWaveform 互斥，避免释放后仍被读写导致 native 崩溃
        for (VadSubscriber sub : snapshot) {
            sub.release();
        }
    }

    private SpeechSegment toSegment(com.k2fsa.sherpa.onnx.SpeechSegment seg) {
        long startMs = seg.getStart() * 1000L / sampleRate;
        long endMs = startMs + seg.getSamples().length * 1000L / sampleRate;
        return new SpeechSegment(Pcm16.fromFloats(seg.getSamples()), sampleRate, startMs, endMs);
    }

    private final class VadSubscriber implements Flow.Subscriber<byte[]> {
        private final Flow.Subscriber<?> downstream;
        private final boolean emitEvents;
        private final Vad vad;
        private final Object lock = new Object();
        private byte[] pending = new byte[0];
        private boolean speechActive;
        private boolean terminated;
        private boolean released;

        VadSubscriber(Flow.Subscriber<?> downstream, boolean emitEvents) {
            this.downstream = downstream;
            this.emitEvents = emitEvents;
            synchronized (SherpaVadEngine.this) {
                if (!running) throw new IllegalStateException("SherpaVadEngine 已关闭");
                this.vad = new Vad(config);
                activeSubscribers.add(this);
            }
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            downstream.onSubscribe(
                    new Flow.Subscription() {
                        @Override
                        public void request(long n) {
                            subscription.request(n);
                        }

                        @Override
                        public void cancel() {
                            release();
                            subscription.cancel();
                        }
                    });
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(byte[] frame) {
            if (frame == null || frame.length == 0) return;
            synchronized (lock) {
                if (terminated) return;
                byte[] merged = PcmFrames.concat(pending, frame);
                int windowByteCount = frameBytes();
                int offset = 0;
                while (merged.length - offset >= windowByteCount) {
                    vad.acceptWaveform(Pcm16.toFloats(merged, offset, windowByteCount));
                    offset += windowByteCount;
                    drainWindowLocked();
                }
                pending =
                        offset < merged.length
                                ? Arrays.copyOfRange(merged, offset, merged.length)
                                : new byte[0];
            }
        }

        private void drainWindowLocked() {
            boolean active = vad.isSpeechDetected();
            emitActivity(active);
            while (!vad.empty()) {
                com.k2fsa.sherpa.onnx.SpeechSegment seg = vad.front();
                vad.pop();
                SpeechSegment speechSegment = toSegment(seg);
                emit(emitEvents ? VadEvent.segment(speechSegment) : speechSegment);
            }
        }

        private void emitActivity(boolean active) {
            if (!emitEvents) {
                speechActive = active;
            } else if (active && !speechActive) {
                speechActive = true;
                emit(VadEvent.speechStart());
            } else if (!active && speechActive) {
                speechActive = false;
                emit(VadEvent.speechEnd());
            }
        }

        private boolean release() {
            synchronized (lock) {
                terminated = true;
                if (released) return false;
                released = true;
                activeSubscribers.remove(this);
                try {
                    vad.release();
                } catch (Throwable ignored) {
                    // 关闭阶段忽略 native Vad 释放异常
                }
                return true;
            }
        }

        @SuppressWarnings("unchecked")
        private void emit(Object event) {
            ((Flow.Subscriber<Object>) downstream).onNext(event);
        }

        @Override
        public void onError(Throwable throwable) {
            if (release()) downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            synchronized (lock) {
                if (terminated) return;
                if (pending.length >= 2) vad.acceptWaveform(Pcm16.toFloats(pending));
                vad.flush();
                drainWindowLocked();
                if (speechActive) {
                    speechActive = false;
                    if (emitEvents) emit(VadEvent.speechEnd());
                }
            }
            if (release()) downstream.onComplete();
        }
    }
}
