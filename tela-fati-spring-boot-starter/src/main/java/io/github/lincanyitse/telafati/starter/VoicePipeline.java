package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.VadEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 语音对话编排：麦克风/VAD 帧流 -> VAD 切句 -> ASR 识别 -> LLM -> TTS 音频。
 *
 * <p>两种模式：
 *
 * <ul>
 *   <li>{@link #listenAndRespond(Flow.Publisher, Consumer)} 半双工：按语音段串行处理，适合有限文件输入。
 *   <li>{@link #listenAndRespond(Flow.Publisher, Callbacks)} 全双工 barge-in：ASR/LLM/TTS 在专用工作线程执行，
 *       不阻塞 VAD 事件线程；SPEECH_START 立即取消当前回答（代际 token 丢弃迟到音频与过期回调）， 每个回答的 onResponseEnd 严格只触发一次。
 * </ul>
 */
public final class VoicePipeline {

    private static final System.Logger LOG = System.getLogger(VoicePipeline.class.getName());

    private final StreamingVadEngine vad;
    private final AsrEngine asr;
    private final TelaFatiPipeline respondPipeline;
    private final ChatSession chatSession;

    /**
     * 创建语音对话编排（无多轮会话，每段语音独立作答）。
     *
     * @param vad 流式 VAD 引擎
     * @param asr ASR 引擎
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     */
    public VoicePipeline(
            StreamingVadEngine vad, AsrEngine asr, StreamingLlmEngine llm, StreamingTtsEngine tts) {
        this(vad, asr, llm, tts, null);
    }

    /**
     * 创建语音对话编排。
     *
     * @param vad 流式 VAD 引擎
     * @param asr ASR 引擎
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     * @param chatSession 多轮对话会话（{@code null} 表示无历史，每段语音独立作答）
     */
    public VoicePipeline(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            ChatSession chatSession) {
        this.vad = Objects.requireNonNull(vad, "vad");
        this.asr = Objects.requireNonNull(asr, "asr");
        this.respondPipeline =
                new TelaFatiPipeline(
                        Objects.requireNonNull(llm, "llm"), Objects.requireNonNull(tts, "tts"));
        this.chatSession = chatSession;
    }

    /**
     * 半双工模式：按 VAD 语音段串行处理（识别 -> 作答 -> 下一段），适合有限文件输入。
     *
     * @param micFrames 麦克风 PCM 帧流（单声道 16kHz）
     * @param onUserText 每段语音识别文本回调（{@code null} 忽略）
     * @return TTS 音频字节块流，编码取决于注入的 {@code StreamingTtsEngine}
     */
    public Flow.Publisher<byte[]> listenAndRespond(
            Flow.Publisher<byte[]> micFrames, Consumer<String> onUserText) {
        Objects.requireNonNull(micFrames, "micFrames");
        Consumer<String> listener = onUserText == null ? text -> {} : onUserText;
        return subscriber ->
                vad.detect(micFrames).subscribe(new SegmentToResponse(subscriber, listener));
    }

    /**
     * 全双工回调集合：ASR/LLM/TTS 在专用工作线程执行，不阻塞 VAD 事件线程。
     *
     * @param onUserText 每段语音识别文本回调（可为 {@code null}，忽略文本）
     * @param onBargeIn 检测到用户插话并打断当前回答时触发（回答进行中）
     * @param onSpeechStart VAD 检测到语音开始时触发
     * @param onSpeechEnd VAD 检测到语音结束时触发
     * @param onResponseStart 当前回答音频开始下发前触发（每段识别文本至多一次）
     * @param onResponseEnd 当前回答结束时触发（每条回答严格一次，被打断也会触发）
     * @param onTurnError 当前回合 ASR/LLM/TTS 失败时触发；会话保持监听，不终止整条流
     */
    public record Callbacks(
            Consumer<String> onUserText,
            Runnable onBargeIn,
            Runnable onSpeechStart,
            Runnable onSpeechEnd,
            Runnable onResponseStart,
            Runnable onResponseEnd,
            Consumer<Throwable> onTurnError) {

        /**
         * 便捷构造：只关心识别文本与打断回调，其余回调为空。
         *
         * @param onUserText 每段语音识别文本回调
         * @param onBargeIn 打断当前回答时触发
         */
        public Callbacks(Consumer<String> onUserText, Runnable onBargeIn) {
            this(onUserText, onBargeIn, null, null, null, null, null);
        }

        /**
         * 兼容旧 6 参构造：不含回合错误回调。
         *
         * @param onUserText 每段语音识别文本回调
         * @param onBargeIn 打断当前回答时触发
         * @param onSpeechStart 语音开始
         * @param onSpeechEnd 语音结束
         * @param onResponseStart 回答开始
         * @param onResponseEnd 回答结束
         */
        public Callbacks(
                Consumer<String> onUserText,
                Runnable onBargeIn,
                Runnable onSpeechStart,
                Runnable onSpeechEnd,
                Runnable onResponseStart,
                Runnable onResponseEnd) {
            this(
                    onUserText,
                    onBargeIn,
                    onSpeechStart,
                    onSpeechEnd,
                    onResponseStart,
                    onResponseEnd,
                    null);
        }
    }

    /**
     * 全双工模式（barge-in）：VAD 事件驱动，用户开口立即打断当前回答； SPEECH_START 触发取消，代际 token 丢弃迟到音频与过期回调。
     *
     * @param micFrames 麦克风 PCM 帧流（单声道 16kHz）
     * @param callbacks 回调集合
     * @return TTS 音频字节块流，编码取决于注入的 {@code StreamingTtsEngine}
     */
    public Flow.Publisher<byte[]> listenAndRespond(
            Flow.Publisher<byte[]> micFrames, Callbacks callbacks) {
        Objects.requireNonNull(micFrames, "micFrames");
        Objects.requireNonNull(callbacks, "callbacks");
        return subscriber ->
                vad.detectEvents(micFrames).subscribe(new DuplexSession(subscriber, callbacks));
    }

    private void runHook(Runnable hook) {
        if (hook == null) return;
        try {
            hook.run();
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "pipeline callback hook threw: " + t.getMessage());
        }
    }

    private void runTextHook(Consumer<String> hook, String text) {
        if (hook == null) return;
        try {
            hook.accept(text);
        } catch (Throwable t) {
            LOG.log(
                    System.Logger.Level.WARNING,
                    "pipeline text callback hook threw: " + t.getMessage());
        }
    }

    private void runErrorHook(Consumer<Throwable> hook, Throwable error) {
        if (hook == null) return;
        try {
            hook.accept(error);
        } catch (Throwable t) {
            LOG.log(
                    System.Logger.Level.WARNING,
                    "pipeline error callback hook threw: " + t.getMessage());
        }
    }

    private final class DuplexSession implements Flow.Subscriber<VadEvent> {
        private final Flow.Subscriber<? super byte[]> downstream;
        private final Callbacks callbacks;
        private final Consumer<String> onUserText;
        private final Object lock = new Object();
        private final ExecutorService worker =
                Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "tela-voice-turn");
                    t.setDaemon(true);
                    return t;
                });

        private long generation;
        private boolean responding;
        private boolean responseStarted;
        private boolean vadEnded;
        private boolean terminated;
        private Flow.Subscription vadSubscription;
        private Flow.Subscription responseSubscription;
        private CountDownLatch turnLatch;

        DuplexSession(Flow.Subscriber<? super byte[]> downstream, Callbacks callbacks) {
            this.downstream = downstream;
            this.callbacks = callbacks;
            this.onUserText = callbacks.onUserText() != null ? callbacks.onUserText() : text -> {};
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.vadSubscription = subscription;
            downstream.onSubscribe(
                    new Flow.Subscription() {
                        @Override
                        public void request(long n) {
                            subscription.request(n);
                        }

                        @Override
                        public void cancel() {
                            DuplexSession.this.cancelSession();
                        }
                    });
            subscription.request(Long.MAX_VALUE);
        }

        private void cancelSession() {
            terminate();
        }

        private boolean terminate() {
            Flow.Subscription vadSub, respSub;
            synchronized (lock) {
                if (terminated) return false;
                terminated = true;
                generation++;
                vadSub = vadSubscription;
                respSub = responseSubscription;
                if (turnLatch != null) turnLatch.countDown();
            }
            if (respSub != null) respSub.cancel();
            if (vadSub != null) vadSub.cancel();
            worker.shutdownNow();
            return true;
        }

        private boolean isCurrent(long gen) {
            synchronized (lock) {
                return !terminated && gen == generation;
            }
        }

        @Override
        public void onNext(VadEvent event) {
            if (event == null) return;
            switch (event.type()) {
                case SPEECH_START -> {
                    runHook(callbacks.onSpeechStart());
                    Flow.Subscription subToCancel = null;
                    CountDownLatch latchToRelease = null;
                    boolean doBarge = false;
                    boolean sendEnd = false;
                    synchronized (lock) {
                        if (terminated) return;
                        if (responding) {
                            responding = false;
                            generation++;
                            doBarge = true;
                            subToCancel = responseSubscription;
                            responseSubscription = null;
                            latchToRelease = turnLatch;
                            sendEnd = responseStarted;
                            responseStarted = false;
                        }
                    }
                    if (subToCancel != null) subToCancel.cancel();
                    if (latchToRelease != null) latchToRelease.countDown();
                    if (doBarge) {
                        runHook(callbacks.onBargeIn());
                        if (sendEnd) runHook(callbacks.onResponseEnd());
                        maybeComplete();
                    }
                }
                case SPEECH_END -> runHook(callbacks.onSpeechEnd());
                case SPEECH_SEGMENT -> {
                    if (event.segment() == null) return;
                    long myGen;
                    CountDownLatch latch = new CountDownLatch(1);
                    synchronized (lock) {
                        if (terminated || responding || vadEnded) return;
                        responding = true;
                        responseStarted = false;
                        myGen = generation;
                        turnLatch = latch;
                    }
                    try {
                        worker.execute(() -> runTurn(event.segment(), myGen, latch));
                    } catch (RejectedExecutionException e) {
                        synchronized (lock) {
                            responding = false;
                        }
                        maybeComplete();
                    }
                }
                default -> {}
            }
        }

        private void runTurn(SpeechSegment segment, long myGen, CountDownLatch latch) {
            String text;
            try {
                String raw = asr.transcribe(segment);
                text = raw == null ? "" : raw.strip();
            } catch (Throwable t) {
                latch.countDown();
                failTurn(myGen, t);
                return;
            }
            if (!isCurrent(myGen)) {
                latch.countDown();
                return;
            }

            runTextHook(onUserText, text);
            if (text.isEmpty()) {
                synchronized (lock) {
                    if (myGen == generation) responding = false;
                }
                latch.countDown();
                maybeComplete();
                return;
            }

            boolean startFired;
            synchronized (lock) {
                startFired = !terminated && myGen == generation;
                if (startFired) {
                    responseStarted = true;
                }
            }
            if (!startFired) {
                latch.countDown();
                return;
            }
            runHook(callbacks.onResponseStart());

            AtomicReference<Throwable> turnError = new AtomicReference<>();
            Flow.Publisher<byte[]> audio =
                    chatSession != null
                            ? respondPipeline.speak(text, chatSession)
                            : respondPipeline.speak(text);

            audio.subscribe(
                    new Flow.Subscriber<>() {
                        @Override
                        public void onSubscribe(Flow.Subscription subscription) {
                            boolean stale;
                            synchronized (lock) {
                                stale = terminated || myGen != generation;
                                if (!stale) responseSubscription = subscription;
                            }
                            if (stale) {
                                subscription.cancel();
                                latch.countDown();
                                return;
                            }
                            subscription.request(Long.MAX_VALUE);
                        }

                        @Override
                        public void onNext(byte[] chunk) {
                            if (chunk != null && chunk.length > 0 && isCurrent(myGen)) {
                                downstream.onNext(chunk);
                            }
                        }

                        @Override
                        public void onError(Throwable throwable) {
                            turnError.set(throwable);
                            latch.countDown();
                        }

                        @Override
                        public void onComplete() {
                            latch.countDown();
                        }
                    });

            boolean finishedInTime = false;
            try {
                finishedInTime = latch.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!finishedInTime) {
                Flow.Subscription hung;
                synchronized (lock) {
                    hung = responseSubscription;
                }
                if (hung != null) hung.cancel();
                turnError.compareAndSet(null, new IllegalStateException("语音回合超时（60s）"));
            }

            Throwable failure = turnError.get();
            if (failure != null) {
                failTurn(myGen, failure);
                return;
            }
            boolean callEnd = false;
            synchronized (lock) {
                if (myGen == generation) {
                    responseSubscription = null;
                    responding = false;
                    callEnd = responseStarted;
                    responseStarted = false;
                }
            }
            if (callEnd) runHook(callbacks.onResponseEnd());
            maybeComplete();
        }

        private void failTurn(long myGen, Throwable t) {
            boolean current;
            boolean started;
            synchronized (lock) {
                current = !terminated && myGen == generation;
                started = responseStarted;
                if (current) {
                    responding = false;
                    responseSubscription = null;
                    responseStarted = false;
                }
            }
            if (!current) {
                maybeComplete();
                return;
            }
            LOG.log(System.Logger.Level.WARNING, "voice turn failed: " + t);
            // 先 onTurnError 再 onResponseEnd：调用方（如 Realtime）可在 onTurnError 中以 failed 认领终止事件，
            // 随后 onResponseEnd 看到回答已结束不会重复发完成事件
            runErrorHook(callbacks.onTurnError(), t);
            if (started) runHook(callbacks.onResponseEnd());
            maybeComplete();
        }

        private void failSession(Throwable t) {
            if (terminate()) downstream.onError(t);
        }

        private void maybeComplete() {
            boolean completeNow;
            synchronized (lock) {
                completeNow = vadEnded && !responding && !terminated;
                if (completeNow) terminated = true;
            }
            if (completeNow) {
                worker.shutdown();
                downstream.onComplete();
            }
        }

        @Override
        public void onError(Throwable throwable) {
            failSession(throwable);
        }

        @Override
        public void onComplete() {
            synchronized (lock) {
                vadEnded = true;
            }
            maybeComplete();
        }
    }

    /** 半双工（VAD 语音段 -> ASR -> 回答音频）：段与段严格串行。 */
    private final class SegmentToResponse implements Flow.Subscriber<SpeechSegment> {
        private final Flow.Subscriber<? super byte[]> downstream;
        private final Consumer<String> onUserText;
        private boolean responding;
        private boolean vadEnded;

        SegmentToResponse(Flow.Subscriber<? super byte[]> downstream, Consumer<String> onUserText) {
            this.downstream = downstream;
            this.onUserText = onUserText;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            downstream.onSubscribe(subscription);
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public synchronized void onNext(SpeechSegment segment) {
            if (responding || segment == null) return;
            responding = true;
            try {
                String text = asr.transcribe(segment);
                text = text == null ? "" : text.strip();
                onUserText.accept(text);
                if (text.isEmpty()) {
                    responding = false;
                    maybeComplete();
                    return;
                }
                Flow.Publisher<byte[]> audio =
                        chatSession != null
                                ? respondPipeline.speak(text, chatSession)
                                : respondPipeline.speak(text);
                audio.subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(byte[] chunk) {
                                downstream.onNext(chunk);
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                downstream.onError(throwable);
                            }

                            @Override
                            public synchronized void onComplete() {
                                SegmentToResponse.this.responding = false;
                                SegmentToResponse.this.maybeComplete();
                            }
                        });
            } catch (Throwable t) {
                downstream.onError(t);
            }
        }

        private synchronized void maybeComplete() {
            if (vadEnded && !responding) downstream.onComplete();
        }

        @Override
        public void onError(Throwable throwable) {
            downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            synchronized (this) {
                vadEnded = true;
            }
            maybeComplete();
        }
    }
}
