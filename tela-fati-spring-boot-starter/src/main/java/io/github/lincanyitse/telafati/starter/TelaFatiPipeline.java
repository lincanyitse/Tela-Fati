package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.text.SentenceSplitter;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * Tela Fati 编排流水线：LLM 流式输出 → 分句 → 逐句 TTS 合成音频。
 * 句子在 LLM 增量流上实时切出，切出即合成（边想边说）；
 * 句级合成串行执行，天然形成对 LLM 的反压。
 */
public final class TelaFatiPipeline {

    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine tts;
    private final int maxSentenceLength;

    public TelaFatiPipeline(StreamingLlmEngine llm, StreamingTtsEngine tts) {
        this(llm, tts, SentenceSplitter.DEFAULT_MAX_LENGTH);
    }

    public TelaFatiPipeline(StreamingLlmEngine llm, StreamingTtsEngine tts, int maxSentenceLength) {
        this.llm = Objects.requireNonNull(llm, "llm must not be null");
        this.tts = Objects.requireNonNull(tts, "tts must not be null");
        this.maxSentenceLength = maxSentenceLength;
    }

    /**
     * prompt → 音频块流（PCM16）。
     */
    public Flow.Publisher<byte[]> speak(String prompt) {
        return speak(prompt, Map.of(), Map.of());
    }

    /**
     * 带多轮记忆的合成：经 {@link ChatSession} 携带历史对话，回复自动写入会话。
     */
    public Flow.Publisher<byte[]> speak(String prompt, ChatSession session) {
        Objects.requireNonNull(session, "session must not be null");
        return subscriber -> session.chatStream(prompt)
                .subscribe(new SentenceToSpeech(subscriber, tts, Map.of(), maxSentenceLength));
    }

    /**
     * prompt → 音频块流（PCM16）。
     *
     * @param llmOptions 透传 LLM 引擎 options（如 system、temperature）
     * @param ttsOptions 透传 TTS 引擎 options（如 speaker、speed）
     */
    public Flow.Publisher<byte[]> speak(String prompt, Map<String, Object> llmOptions, Map<String, Object> ttsOptions) {
        Objects.requireNonNull(prompt, "prompt must not be null");
        Map<String, Object> llmOpts = llmOptions == null ? Map.of() : llmOptions;
        Map<String, Object> ttsOpts = ttsOptions == null ? Map.of() : ttsOptions;
        return subscriber -> llm.chatStream(prompt, llmOpts)
                .subscribe(new SentenceToSpeech(subscriber, tts, ttsOpts, maxSentenceLength));
    }

    private static final class SentenceToSpeech implements Flow.Subscriber<TelaFatiEvent> {

        private final Flow.Subscriber<? super byte[]> downstream;
        private final StreamingTtsEngine tts;
        private final Map<String, Object> ttsOptions;
        private final SentenceSplitter splitter;

        SentenceToSpeech(Flow.Subscriber<? super byte[]> downstream,
                         StreamingTtsEngine tts, Map<String, Object> ttsOptions, int maxSentenceLength) {
            this.downstream = downstream;
            this.tts = tts;
            this.ttsOptions = ttsOptions;
            this.splitter = new SentenceSplitter(maxSentenceLength);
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
        public void onNext(TelaFatiEvent event) {
            if (!(event instanceof TextEvent textEvent)) {
                return;
            }
            for (String sentence : splitter.offer(textEvent.text())) {
                synthesizeAndEmit(sentence);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            for (String sentence : splitter.complete()) {
                synthesizeAndEmit(sentence);
            }
            downstream.onComplete();
        }

        private void synthesizeAndEmit(String sentence) {
            List<byte[]> chunks = FlowCollectors.collectList(tts.synthesizeStream(sentence, ttsOptions));
            for (byte[] chunk : chunks) {
                downstream.onNext(chunk);
            }
        }
    }
}
