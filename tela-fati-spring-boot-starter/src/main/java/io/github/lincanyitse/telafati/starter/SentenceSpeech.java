package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.text.SentenceSplitter;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * LLM 事件流分句送 TTS 合成的共享订阅器（包级内部复用）：把非文本事件回调透传给 {@code eventListener}（如工具调用与结束原因）， 把 {@link
 * TextEvent} 文本经 {@link SentenceSplitter} 分句后逐句合成下发。取消时级联取消 LLM 与当前句 TTS 订阅。
 */
final class SentenceSpeech implements Flow.Subscriber<TelaFatiEvent> {

    private final Flow.Subscriber<? super byte[]> downstream;
    private final StreamingTtsEngine tts;
    private final Map<String, Object> ttsOptions;
    private final SentenceSplitter splitter;
    private final Consumer<TelaFatiEvent> eventListener;
    private final AtomicReference<Flow.Subscription> activeSub = new AtomicReference<>();
    private final Object lock = new Object();
    private boolean cancelled;

    SentenceSpeech(
            StreamingTtsEngine tts,
            Flow.Subscriber<? super byte[]> downstream,
            Map<String, Object> ttsOptions,
            int maxSentenceLength,
            Consumer<TelaFatiEvent> eventListener) {
        this.tts = tts;
        this.downstream = downstream;
        this.ttsOptions = ttsOptions == null ? Map.of() : ttsOptions;
        this.splitter = new SentenceSplitter(maxSentenceLength);
        this.eventListener = eventListener;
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
                        SentenceSpeech.this.cancel();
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
        if (cancelled || event == null) return;
        if (eventListener != null) {
            try {
                eventListener.accept(event);
            } catch (Throwable ignored) {
                // 非文本事件观察者异常不影响主流合成
            }
        }
        if (!(event instanceof TextEvent textEvent)) return;
        for (String sentence : splitter.offer(textEvent.text())) {
            if (cancelled) return;
            synthesizeAndEmit(sentence);
        }
    }

    @Override
    public void onError(Throwable throwable) {
        Flow.Subscription current;
        synchronized (lock) {
            if (cancelled) return;
            cancelled = true;
            current = activeSub.getAndSet(null);
        }
        if (current != null) current.cancel();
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
        List<byte[]> chunks = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicReference<Flow.Subscription> ttsSubRef = new AtomicReference<>();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);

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
                if (System.nanoTime() >= deadlineNanos) {
                    Flow.Subscription s = ttsSubRef.get();
                    if (s != null) s.cancel();
                    onError(new IllegalStateException("TTS 流合成超时（30s）"));
                    return;
                }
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
