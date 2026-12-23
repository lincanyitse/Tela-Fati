package io.github.lincanyitse.telafati.vad;

import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.EventType;
import io.github.lincanyitse.telafati.event.VadEvent;
import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 自研自适应能量 VAD（造轮子，零模型 / 零 native 依赖，开箱即用）：
 *
 * <ul>
 *   <li>逐窗计算 RMS 能量（dBFS）与过零率（ZCR），维护慢速自适应噪声底估计。
 *   <li>前导环（pre-speech）保留起音，最小语音时长确认防咔哒误触发，静音挂起（hangover）切句。
 *   <li>支持最大句长强制切分、尾部保留 padding、即时 SPEECH_START / SPEECH_END 事件（用于 barge-in）。
 *   <li>每次订阅独立维护 Session 状态，天然支持多流并发订阅。
 * </ul>
 */
public final class AdaptiveVadEngine implements StreamingVadEngine {

    private final int sampleRate;
    private final int windowSamples;
    private final int windowMs;
    private final double speechSnrDb;
    private final double minEnergyDb;
    private final int minSpeechMs;
    private final int minSilenceMs;
    private final int preSpeechMs;
    private final int tailPaddingMs;
    private final int maxSpeechMs;
    private volatile boolean running = true;

    /**
     * 使用默认参数创建：20ms 分析窗、SNR 阈值 12dB、最小能量 -45dBFS、 最短语音 100ms、静音挂起 500ms、前导保留 200ms、尾部保留 200ms、最大句长
     * 20s。
     *
     * @param sampleRate 采样率（Hz），常用 16000
     */
    public AdaptiveVadEngine(int sampleRate) {
        this(sampleRate, 20, 12.0, -45.0, 100, 500, 200, 200, 20_000);
    }

    /**
     * 全参数构造。
     *
     * @param sampleRate 采样率（Hz），必须为正
     * @param windowMs 能量 / 过零率分析窗时长（毫秒），必须为正
     * @param speechSnrDb 判定为语音所需的最小信噪比（dB，相对自适应噪声底）；过零率偏高时自动加 6dB
     * @param minEnergyDb 绝对能量下限（dBFS），低于该值一律视为非语音
     * @param minSpeechMs 确认语音所需的最短语音时长（毫秒），防止咔哒声误触发
     * @param minSilenceMs 切句所需的静音挂起时长（毫秒）
     * @param preSpeechMs 语音段开头向前保留的前导时长（毫秒），保住起音
     * @param tailPaddingMs 句尾保留的静音时长（毫秒），切句时比挂起少保留的部分被裁剪
     * @param maxSpeechMs 单句最大时长（毫秒），达到后强制切分，必须不小于 minSpeechMs
     * @throws IllegalArgumentException 任一参数非法时抛出
     */
    public AdaptiveVadEngine(
            int sampleRate,
            int windowMs,
            double speechSnrDb,
            double minEnergyDb,
            int minSpeechMs,
            int minSilenceMs,
            int preSpeechMs,
            int tailPaddingMs,
            int maxSpeechMs) {
        if (sampleRate <= 0
                || windowMs <= 0
                || minSpeechMs <= 0
                || minSilenceMs <= 0
                || preSpeechMs < 0
                || tailPaddingMs < 0
                || maxSpeechMs < minSpeechMs) {
            throw new IllegalArgumentException("invalid AdaptiveVadEngine parameters");
        }
        this.sampleRate = sampleRate;
        this.windowMs = windowMs;
        this.windowSamples = Math.max(1, sampleRate * windowMs / 1000);
        this.speechSnrDb = speechSnrDb;
        this.minEnergyDb = minEnergyDb;
        this.minSpeechMs = minSpeechMs;
        this.minSilenceMs = minSilenceMs;
        this.preSpeechMs = preSpeechMs;
        this.tailPaddingMs = tailPaddingMs;
        this.maxSpeechMs = maxSpeechMs;
    }

    @Override
    public Flow.Publisher<SpeechSegment> detect(Flow.Publisher<byte[]> audioStream) {
        Objects.requireNonNull(audioStream, "audioStream");
        return subscriber ->
                audioStream.subscribe(
                        new Bridge(
                                subscriber,
                                e -> e.type() == EventType.SPEECH_SEGMENT ? e.segment() : null));
    }

    @Override
    public Flow.Publisher<VadEvent> detectEvents(Flow.Publisher<byte[]> audioStream) {
        Objects.requireNonNull(audioStream, "audioStream");
        return subscriber -> audioStream.subscribe(new Bridge(subscriber, e -> e));
    }

    @Override
    public int frameBytes() {
        return windowSamples * 2;
    }

    @Override
    public String name() {
        return "adaptive-energy-vad";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        running = false;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private final class Bridge implements Flow.Subscriber<byte[]> {
        private final Flow.Subscriber downstream;
        private final Function<VadEvent, ?> mapper;
        private final Session session = new Session(this::emitEvent);
        private boolean done;

        Bridge(Flow.Subscriber<?> downstream, Function<VadEvent, ?> mapper) {
            this.downstream = downstream;
            this.mapper = mapper;
        }

        private void emitEvent(VadEvent e) {
            Object out = mapper.apply(e);
            if (out != null) downstream.onNext(out);
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            downstream.onSubscribe(subscription);
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(byte[] item) {
            if (done || item == null || item.length == 0) return;
            try {
                session.offerBytes(item);
            } catch (Throwable t) {
                onError(t);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (done) return;
            done = true;
            downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            if (done) return;
            done = true;
            try {
                session.flush();
                downstream.onComplete();
            } catch (Throwable t) {
                downstream.onError(t);
            }
        }
    }

    private final class Session {
        private final Consumer<VadEvent> listener;
        private final int windowBytes = windowSamples * 2;
        private final long maxPendingSamples =
                (preSpeechMs + minSpeechMs + windowMs * 2) * (long) sampleRate / 1000;

        private byte[] carry = new byte[0];
        private double noiseDb = -55.0;
        private boolean inSpeech;
        private long totalSamples;

        private final Deque<byte[]> pending = new ArrayDeque<>();
        private long pendingSamples;

        private ByteArrayOutputStream segmentPcm = new ByteArrayOutputStream();
        private long segmentStartSample;
        private int speechContentMs;
        private int silenceMs;

        Session(Consumer<VadEvent> listener) {
            this.listener = listener;
        }

        void offerBytes(byte[] chunk) {
            byte[] merged = carry.length == 0 ? chunk : PcmFrames.concat(carry, chunk);
            int offset = 0;
            while (merged.length - offset >= windowBytes) {
                onWindow(Arrays.copyOfRange(merged, offset, offset + windowBytes));
                offset += windowBytes;
            }
            carry =
                    offset < merged.length
                            ? Arrays.copyOfRange(merged, offset, merged.length)
                            : new byte[0];
        }

        void flush() {
            if (carry.length >= 2) onWindow(carry);
            carry = new byte[0];
            if (inSpeech) closeSegment();
        }

        private void onWindow(byte[] pcmBytes) {
            int samples = pcmBytes.length / 2;
            int durMs = (int) ((long) samples * 1000 / sampleRate);
            long windowEndSample = totalSamples + samples;

            double[] feat = features(pcmBytes);
            double db = feat[0];
            double zcr = feat[1];
            boolean speech = isSpeechFrame(db, zcr);

            if (!inSpeech && !speech) {
                if (db < noiseDb) noiseDb = 0.8 * noiseDb + 0.2 * db;
                else noiseDb = 0.995 * noiseDb + 0.005 * Math.min(db, noiseDb + 20);
            } else if (inSpeech && silenceMs > 0) {
                noiseDb = 0.98 * noiseDb + 0.02 * Math.min(db, noiseDb + 10);
            }

            if (!inSpeech) {
                pending.addLast(pcmBytes);
                pendingSamples += samples;
                while (pendingSamples > maxPendingSamples && pending.size() > 1) {
                    byte[] removed = pending.pollFirst();
                    pendingSamples -= removed.length / 2;
                }
                long pendingStartSample = windowEndSample - pendingSamples;
                long trailingSpeechSamples = trailingSpeechSamplesInPending();
                long trailingSpeechMs = trailingSpeechSamples * 1000L / sampleRate;

                if (trailingSpeechMs >= minSpeechMs) {
                    inSpeech = true;
                    long speechRunStartSample = windowEndSample - trailingSpeechSamples;
                    long desiredStart =
                            Math.max(
                                    pendingStartSample,
                                    speechRunStartSample - (long) preSpeechMs * sampleRate / 1000);
                    segmentPcm = new ByteArrayOutputStream();
                    long curPos = pendingStartSample;
                    for (byte[] w : pending) {
                        long wSamples = w.length / 2;
                        if (curPos + wSamples > desiredStart) {
                            if (curPos < desiredStart) {
                                int skip = (int) (desiredStart - curPos);
                                short[] sw = Pcm16.toShorts(w);
                                segmentPcm.writeBytes(Pcm16.fromShorts(sw, skip, sw.length - skip));
                            } else {
                                segmentPcm.writeBytes(w);
                            }
                        }
                        curPos += wSamples;
                    }
                    segmentStartSample = desiredStart;
                    speechContentMs = (int) trailingSpeechMs;
                    silenceMs = 0;
                    pending.clear();
                    pendingSamples = 0;
                    listener.accept(VadEvent.speechStart());
                }
            } else {
                segmentPcm.writeBytes(pcmBytes);
                if (speech) {
                    silenceMs = 0;
                    speechContentMs += durMs;
                } else {
                    silenceMs += durMs;
                }
                int totalSegmentMs = segmentPcm.size() * 1000 / (sampleRate * 2);
                if (silenceMs >= minSilenceMs || totalSegmentMs >= maxSpeechMs) {
                    closeSegment();
                }
            }
            totalSamples = windowEndSample;
        }

        private long trailingSpeechSamplesInPending() {
            long s = 0;
            var it = pending.descendingIterator();
            while (it.hasNext()) {
                byte[] w = it.next();
                if (!isSpeechFrameRaw(w)) break;
                s += w.length / 2;
            }
            return s;
        }

        private boolean isSpeechFrameRaw(byte[] pcmBytes) {
            double[] f = features(pcmBytes);
            return isSpeechFrame(f[0], f[1]);
        }

        private void closeSegment() {
            inSpeech = false;
            int trimSilenceMs = Math.max(0, silenceMs - tailPaddingMs);
            int keepSamples =
                    segmentPcm.size() / 2 - (int) ((long) trimSilenceMs * sampleRate / 1000);
            keepSamples = Math.max(0, keepSamples);
            byte[] pcm = Arrays.copyOf(segmentPcm.toByteArray(), keepSamples * 2);

            if (speechContentMs >= minSpeechMs && keepSamples > 0) {
                long startMs = segmentStartSample * 1000L / sampleRate;
                long endMs = startMs + (long) keepSamples * 1000L / sampleRate;
                listener.accept(VadEvent.speechEnd());
                listener.accept(
                        VadEvent.segment(new SpeechSegment(pcm, sampleRate, startMs, endMs)));
            } else {
                listener.accept(VadEvent.speechEnd());
            }

            segmentPcm = new ByteArrayOutputStream();
            speechContentMs = 0;
            silenceMs = 0;
            pending.clear();
            pendingSamples = 0;
        }

        private boolean isSpeechFrame(double db, double zcr) {
            if (db < minEnergyDb) return false;
            double snr = db - noiseDb;
            double requiredSnr = zcr > 0.32 ? speechSnrDb + 6.0 : speechSnrDb;
            return snr >= requiredSnr;
        }

        private double[] features(byte[] pcm) {
            short[] s = Pcm16.toShorts(pcm);
            if (s.length == 0) return new double[] {-140.0, 0.0};
            double sumSq = 0;
            int crossings = 0;
            for (int i = 0; i < s.length; i++) {
                double v = s[i] / 32768.0;
                sumSq += v * v;
                if (i > 0 && s[i] != 0 && s[i - 1] != 0 && ((s[i] > 0) != (s[i - 1] > 0)))
                    crossings++;
            }
            double rms = Math.sqrt(sumSq / s.length);
            double db = 20.0 * Math.log10(Math.max(rms, 1e-7));
            return new double[] {db, (double) crossings / s.length};
        }
    }
}
