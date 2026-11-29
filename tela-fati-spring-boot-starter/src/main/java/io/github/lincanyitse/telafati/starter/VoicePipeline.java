package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.VadEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;

import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/**
 * 语音对话编排：麦克风帧流 → VAD 切句 → ASR 识别 → LLM → TTS 音频。
 * 一轮问答的衔接由本类完成；多轮循环与播放由调用方驱动（半双工，
 * 回答期间到达的语音段会被忽略）。
 */
public final class VoicePipeline {

    private final StreamingVadEngine vad;
    private final AsrEngine asr;
    private final TelaFatiPipeline respondPipeline;
    private final ChatSession chatSession;

    public VoicePipeline(StreamingVadEngine vad, AsrEngine asr,
                         StreamingLlmEngine llm, StreamingTtsEngine tts) {
        this(vad, asr, llm, tts, null);
    }

    /**
     * @param chatSession 多轮记忆会话，null 表示无上下文单轮
     */
    public VoicePipeline(StreamingVadEngine vad, AsrEngine asr,
                         StreamingLlmEngine llm, StreamingTtsEngine tts, ChatSession chatSession) {
        this.vad = Objects.requireNonNull(vad, "vad must not be null");
        this.asr = Objects.requireNonNull(asr, "asr must not be null");
        this.respondPipeline = new TelaFatiPipeline(
                Objects.requireNonNull(llm, "llm must not be null"),
                Objects.requireNonNull(tts, "tts must not be null"));
        this.chatSession = chatSession;
    }

    /**
     * 帧流（麦克风或文件模拟）→ 对话音频流（PCM16 或引擎原生格式）。
     *
     * @param onUserText 识别完成回调（供打印“用户说: …”），可为 null
     */
    public Flow.Publisher<byte[]> listenAndRespond(Flow.Publisher<byte[]> micFrames,
                                                   Consumer<String> onUserText) {
        Objects.requireNonNull(micFrames, "micFrames must not be null");
        Consumer<String> textListener = onUserText == null ? text -> {
        } : onUserText;
        return subscriber -> vad.detect(micFrames)
                .subscribe(new SegmentToResponse(subscriber, textListener));
    }

    /**
     * 双工回调。onSpeechStart/onSpeechEnd 每次语音活动边缘都触发;
     * onResponseStart/onResponseEnd 标记一次回答的生命周期(打断也会触发 End)。
     */
    public record Callbacks(Consumer<String> onUserText, Runnable onBargeIn,
                            Runnable onSpeechStart, Runnable onSpeechEnd,
                            Runnable onResponseStart, Runnable onResponseEnd) {

        public Callbacks(Consumer<String> onUserText, Runnable onBargeIn) {
            this(onUserText, onBargeIn, null, null, null, null);
        }
    }

    /**
     * 可打断（barge-in）版本：回答期间持续监听，检测到用户开口（SPEECH_START）
     * 即取消当前回答并回调 {@code onBargeIn}（调用方可停止播放）。
     * 取消语义：停止向下游发射音频块；底层 HTTP/合成可能跑完但结果被丢弃。
     */
    public Flow.Publisher<byte[]> listenAndRespond(Flow.Publisher<byte[]> micFrames, Callbacks callbacks) {
        Objects.requireNonNull(micFrames, "micFrames must not be null");
        Objects.requireNonNull(callbacks, "callbacks must not be null");
        Consumer<String> textListener = callbacks.onUserText() == null ? text -> {
        } : callbacks.onUserText();
        return subscriber -> vad.detectEvents(micFrames)
                .subscribe(new DuplexSession(subscriber, textListener, callbacks));
    }

    /** 双工会话：SPEECH_START 触发打断，SPEECH_SEGMENT 触发识别与回答。 */
    private final class DuplexSession implements Flow.Subscriber<VadEvent> {

        private final Flow.Subscriber<? super byte[]> downstream;
        private final Consumer<String> onUserText;
        private final Callbacks callbacks;
        private volatile boolean responding;
        private volatile Flow.Subscription responseSubscription;
        private boolean vadEnded;
        private boolean terminated;

        DuplexSession(Flow.Subscriber<? super byte[]> downstream,
                      Consumer<String> onUserText, Callbacks callbacks) {
            this.downstream = downstream;
            this.onUserText = onUserText;
            this.callbacks = callbacks;
        }

        private static void run(Runnable hook) {
            if (hook != null) {
                hook.run();
            }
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
                    Flow.Subscription current = responseSubscription;
                    if (current != null) {
                        current.cancel();
                    }
                }
            });
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(VadEvent event) {
            switch (event.type()) {
                case SPEECH_START -> {
                    run(callbacks.onSpeechStart());
                    if (responding) {
                        responding = false;
                        Flow.Subscription current = responseSubscription;
                        if (current != null) {
                            current.cancel();
                        }
                        run(callbacks.onBargeIn());
                        run(callbacks.onResponseEnd());
                    }
                }
                case SPEECH_END -> run(callbacks.onSpeechEnd());
                case SPEECH_SEGMENT -> {
                    if (!responding) {
                        startResponse(event.segment());
                    }
                }
                default -> {
                }
            }
        }

        private void startResponse(SpeechSegment segment) {
            responding = true;
            String text = asr.transcribe(segment).strip();
            onUserText.accept(text);
            if (text.isEmpty()) {
                responding = false;
                maybeComplete();
                return;
            }
            run(callbacks.onResponseStart());
            Flow.Publisher<byte[]> audio = chatSession != null
                    ? respondPipeline.speak(text, chatSession)
                    : respondPipeline.speak(text);
            audio.subscribe(new DuplexForwarder());
        }

        @Override
        public void onError(Throwable throwable) {
            if (!terminated) {
                terminated = true;
                downstream.onError(throwable);
            }
        }

        @Override
        public void onComplete() {
            vadEnded = true;
            maybeComplete();
        }

        private void maybeComplete() {
            if (vadEnded && !responding && !terminated) {
                terminated = true;
                downstream.onComplete();
            }
        }

        /** 转发当前回答的音频块；打断后迟到的块被丢弃。 */
        private final class DuplexForwarder implements Flow.Subscriber<byte[]> {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                responseSubscription = subscription;
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(byte[] chunk) {
                if (responding) {
                    downstream.onNext(chunk);
                }
            }

            @Override
            public void onError(Throwable throwable) {
                if (!terminated) {
                    terminated = true;
                    downstream.onError(throwable);
                }
            }

            @Override
            public void onComplete() {
                responding = false;
                responseSubscription = null;
                run(callbacks.onResponseEnd());
                maybeComplete();
            }
        }
    }

    /** VAD 语音段 → 识别 → 应答音频；段与段严格串行。 */
    private final class SegmentToResponse implements Flow.Subscriber<SpeechSegment> {

        private final Flow.Subscriber<? super byte[]> downstream;
        private final Consumer<String> onUserText;
        private Flow.Subscription micSubscription;
        private boolean responding;
        private boolean vadEnded;

        SegmentToResponse(Flow.Subscriber<? super byte[]> downstream, Consumer<String> onUserText) {
            this.downstream = downstream;
            this.onUserText = onUserText;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.micSubscription = subscription;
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
        public void onNext(SpeechSegment segment) {
            if (responding) {
                // 半双工：回答期间忽略新的语音段
                return;
            }
            responding = true;
            String text = asr.transcribe(segment).strip();
            onUserText.accept(text);
            if (text.isEmpty()) {
                responding = false;
                maybeComplete();
                return;
            }
            if (chatSession != null) {
                respondPipeline.speak(text, chatSession).subscribe(new ResponseForwarder());
            } else {
                respondPipeline.speak(text).subscribe(new ResponseForwarder());
            }
        }

        @Override
        public void onError(Throwable throwable) {
            downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            vadEnded = true;
            maybeComplete();
        }

        private void maybeComplete() {
            if (vadEnded && !responding) {
                downstream.onComplete();
            }
        }

        /** 把一次回答的音频块转发给下游，完成后解除忙标记。 */
        private final class ResponseForwarder implements Flow.Subscriber<byte[]> {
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
            public void onComplete() {
                responding = false;
                maybeComplete();
            }
        }
    }
}
