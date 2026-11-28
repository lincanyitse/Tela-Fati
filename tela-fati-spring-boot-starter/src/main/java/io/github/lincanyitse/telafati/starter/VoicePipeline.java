package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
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
