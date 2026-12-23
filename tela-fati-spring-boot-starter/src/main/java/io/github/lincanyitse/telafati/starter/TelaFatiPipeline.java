package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.text.SentenceSplitter;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 边想边说流水线：LLM 流式输出实时分句，逐句送 TTS 合成并下发音频块（句级串行形成天然反压）。 相比原版支持取消时下级同时取消 LLM 与当前 TTS 订阅，打断可即时中断当前句合成收集。
 */
public final class TelaFatiPipeline {

    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine tts;
    private final int maxSentenceLength;

    /**
     * 创建流水线，分句最大长度取 {@code SentenceSplitter.DEFAULT_MAX_LENGTH}。
     *
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     */
    public TelaFatiPipeline(StreamingLlmEngine llm, StreamingTtsEngine tts) {
        this(llm, tts, SentenceSplitter.DEFAULT_MAX_LENGTH);
    }

    /**
     * 创建流水线。
     *
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     * @param maxSentenceLength 单句最大长度（字符数），必须为正
     * @throws IllegalArgumentException 当 {@code maxSentenceLength} 非正时
     */
    public TelaFatiPipeline(StreamingLlmEngine llm, StreamingTtsEngine tts, int maxSentenceLength) {
        this.llm = Objects.requireNonNull(llm, "llm");
        this.tts = Objects.requireNonNull(tts, "tts");
        if (maxSentenceLength <= 0)
            throw new IllegalArgumentException("maxSentenceLength must be positive");
        this.maxSentenceLength = maxSentenceLength;
    }

    /**
     * 边想边说：LLM 流式输出实时分句并逐句送 TTS 合成。
     *
     * @param prompt 用户输入文本
     * @return TTS 音频字节块流，编码取决于注入的 {@code StreamingTtsEngine}（如 PCM16 或 MP3）
     */
    public Flow.Publisher<byte[]> speak(String prompt) {
        return speak(prompt, Map.of(), Map.of());
    }

    /**
     * 边想边说并携带多轮会话：经 {@link ChatSession#chatStream(String)} 携带历史、回写历史。
     *
     * @param prompt 用户输入文本
     * @param session 多轮对话会话
     * @return TTS 音频字节块流，编码取决于注入的 {@code StreamingTtsEngine}
     */
    public Flow.Publisher<byte[]> speak(String prompt, ChatSession session) {
        Objects.requireNonNull(session, "session");
        return subscriber -> session.chatStream(prompt).subscribe(new SentenceToSpeech(subscriber));
    }

    /**
     * 边想边说并显式传递 LLM/TTS 选项（无多轮历史）。
     *
     * @param prompt 用户输入文本
     * @param llmOptions LLM 选项（{@code null} 视为空），透传底层引擎
     * @param ttsOptions TTS 选项（{@code null} 视为空），透传底层引擎
     * @return TTS 音频字节块流，编码取决于注入的 {@code StreamingTtsEngine}
     */
    public Flow.Publisher<byte[]> speak(
            String prompt, Map<String, Object> llmOptions, Map<String, Object> ttsOptions) {
        Objects.requireNonNull(prompt, "prompt");
        Map<String, Object> llmOpts = llmOptions == null ? Map.of() : llmOptions;
        Map<String, Object> ttsOpts = ttsOptions == null ? Map.of() : ttsOptions;
        return subscriber ->
                llm.chatStream(prompt, llmOpts)
                        .subscribe(new SentenceToSpeech(subscriber, ttsOpts));
    }

    private final class SentenceToSpeech implements Flow.Subscriber<TelaFatiEvent> {
        private final Flow.Subscriber<? super byte[]> downstream;
        private final Map<String, Object> ttsOptions;
        private final SentenceSplitter splitter = new SentenceSplitter(maxSentenceLength);
        private final AtomicReference<Flow.Subscription> activeSub = new AtomicReference<>();
        private final Object lock = new Object();
        private boolean cancelled;

        SentenceToSpeech(Flow.Subscriber<? super byte[]> downstream) {
            this(downstream, Map.of());
        }

        SentenceToSpeech(
                Flow.Subscriber<? super byte[]> downstream, Map<String, Object> ttsOptions) {
            this.downstream = downstream;
            this.ttsOptions = ttsOptions == null ? Map.of() : ttsOptions;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            activeSub.set(subscription);
            downstream.onSubscribe(
                    new Flow.Subscription() {
                        @Override
                        public void request(long n) {
                            subscription.request(n);
                        }

                        @Override
                        public void cancel() {
                            SentenceToSpeech.this.cancel();
                        }
                    });
            subscription.request(Long.MAX_VALUE);
        }

        private void cancel() {
            Flow.Subscription current;
            synchronized (lock) {
                if (cancelled) return;
                cancelled = true;
                current = activeSub.getAndSet(null);
            }
            if (current != null) current.cancel();
        }

        @Override
        public void onNext(TelaFatiEvent event) {
            if (cancelled || !(event instanceof TextEvent textEvent)) return;
            for (String sentence : splitter.offer(textEvent.text())) {
                if (cancelled) return;
                synthesizeAndEmit(sentence);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            synchronized (lock) {
                if (cancelled) return;
                cancelled = true;
            }
            downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            for (String sentence : splitter.complete()) {
                if (cancelled) return;
                synthesizeAndEmit(sentence);
            }
            synchronized (lock) {
                if (cancelled) return;
                cancelled = true;
            }
            downstream.onComplete();
        }

        private void synthesizeAndEmit(String sentence) {
            // 带可取消句柄的同步收集：取消订阅立即中断等待，不傻等整句 TTS 跑完
            List<byte[]> chunks = new ArrayList<>();
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicReference<Flow.Subscription> ttsSubRef = new AtomicReference<>();

            tts.synthesizeStream(sentence, ttsOptions)
                    .subscribe(
                            new Flow.Subscriber<>() {
                                @Override
                                public void onSubscribe(Flow.Subscription subscription) {
                                    ttsSubRef.set(subscription);
                                    if (cancelled) {
                                        subscription.cancel();
                                        done.countDown();
                                        return;
                                    }
                                    subscription.request(Long.MAX_VALUE);
                                }

                                @Override
                                public void onNext(byte[] item) {
                                    synchronized (chunks) {
                                        chunks.add(item);
                                    }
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

            try {
                while (true) {
                    if (cancelled) {
                        Flow.Subscription s = ttsSubRef.get();
                        if (s != null) s.cancel();
                        done.await(50, TimeUnit.MILLISECONDS);
                        return;
                    }
                    if (done.await(100, TimeUnit.MILLISECONDS)) break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Flow.Subscription s = ttsSubRef.get();
                if (s != null) s.cancel();
                return;
            }
            if (error.get() != null) {
                onError(error.get());
                return;
            }
            List<byte[]> snapshot;
            synchronized (chunks) {
                snapshot = List.copyOf(chunks);
            }
            for (byte[] c : snapshot) {
                if (cancelled) return;
                downstream.onNext(c);
            }
        }
    }
}
