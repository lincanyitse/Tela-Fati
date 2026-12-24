package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.VadEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class VoicePipelineTurnErrorTest {

    private static final SpeechSegment SEGMENT = new SpeechSegment(new byte[640], 16000, 0, 20);

    @Test
    void asrFailureEndsTurnWithoutKillingSession() throws Exception {
        AtomicReference<Flow.Subscriber<? super VadEvent>> vadSinkRef = new AtomicReference<>();
        CountDownLatch vadSubscribed = new CountDownLatch(1);
        StreamingVadEngine vad = scriptedVad(vadSinkRef, vadSubscribed);

        AtomicInteger asrCalls = new AtomicInteger();
        AsrEngine asr =
                new AsrEngine() {
                    @Override
                    public String transcribe(SpeechSegment segment) {
                        if (asrCalls.getAndIncrement() == 0) {
                            throw new IllegalStateException("asr boom");
                        }
                        return "第二轮。";
                    }

                    @Override
                    public String name() {
                        return "flaky-asr";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };

        List<String> order = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<String> userTexts = new CopyOnWriteArrayList<>();
        CountDownLatch firstError = new CountDownLatch(1);
        CountDownLatch secondText = new CountDownLatch(1);
        AtomicReference<Throwable> streamError = new AtomicReference<>();
        CountDownLatch streamDone = new CountDownLatch(1);

        VoicePipeline pipeline = new VoicePipeline(vad, asr, echoLlm(), pcmTts());
        pipeline.listenAndRespond(
                        subscriber -> {},
                        new VoicePipeline.Callbacks(
                                text -> {
                                    userTexts.add(text);
                                    secondText.countDown();
                                },
                                null,
                                null,
                                null,
                                () -> order.add("start"),
                                () -> order.add("end"),
                                err -> {
                                    order.add("error:" + err.getMessage());
                                    firstError.countDown();
                                }))
                .subscribe(noopSubscriber(streamError, streamDone));

        assertTrue(vadSubscribed.await(2, TimeUnit.SECONDS));
        Flow.Subscriber<? super VadEvent> sink = vadSinkRef.get();
        sink.onNext(VadEvent.segment(SEGMENT));
        assertTrue(firstError.await(3, TimeUnit.SECONDS), "回合错误应回调 onTurnError");
        assertNull(streamError.get(), "回合错误不得终止整条会话流");
        assertEquals(List.of("error:asr boom"), order, "ASR 尚未开始回答就失败时不应触发 onResponseEnd");

        sink.onNext(VadEvent.segment(SEGMENT));
        assertTrue(secondText.await(3, TimeUnit.SECONDS), "后续语音段仍应被识别");
        assertEquals(List.of("第二轮。"), userTexts);
        assertEquals(1L, streamDone.getCount(), "会话流应保持打开");
        sink.onComplete();
        assertTrue(streamDone.await(3, TimeUnit.SECONDS));
        assertNull(streamError.get());
    }

    @Test
    void ttsFailureNotifiesErrorBeforeSingleResponseEndAndKeepsSession() throws Exception {
        AtomicReference<Flow.Subscriber<? super VadEvent>> vadSinkRef = new AtomicReference<>();
        CountDownLatch vadSubscribed = new CountDownLatch(1);
        StreamingVadEngine vad = scriptedVad(vadSinkRef, vadSubscribed);

        AtomicInteger ttsCalls = new AtomicInteger();
        StreamingTtsEngine flakyTts =
                new StreamingTtsEngine() {
                    @Override
                    public Flow.Publisher<byte[]> synthesizeStream(
                            String text, Map<String, Object> options) {
                        if (ttsCalls.getAndIncrement() == 0) {
                            return subscriber -> {
                                subscriber.onSubscribe(FlowPublishers.EmptySubscription.INSTANCE);
                                subscriber.onError(new IllegalStateException("tts boom"));
                            };
                        }
                        return FlowPublishers.of(new byte[640]);
                    }

                    @Override
                    public String name() {
                        return "flaky-tts";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };

        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch firstTurnEnded = new CountDownLatch(1);
        CountDownLatch secondTurnEnded = new CountDownLatch(1);
        AtomicReference<Throwable> streamError = new AtomicReference<>();
        CountDownLatch streamDone = new CountDownLatch(1);

        VoicePipeline pipeline = new VoicePipeline(vad, fixedAsr("你好"), echoLlm(), flakyTts);
        pipeline.listenAndRespond(
                        subscriber -> {},
                        new VoicePipeline.Callbacks(
                                text -> {},
                                null,
                                null,
                                null,
                                () -> order.add("start"),
                                () -> {
                                    order.add("end");
                                    if (ttsCalls.get() == 1) firstTurnEnded.countDown();
                                    else secondTurnEnded.countDown();
                                },
                                err -> order.add("error:" + err.getMessage())))
                .subscribe(noopSubscriber(streamError, streamDone));

        assertTrue(vadSubscribed.await(2, TimeUnit.SECONDS));
        Flow.Subscriber<? super VadEvent> sink = vadSinkRef.get();
        sink.onNext(VadEvent.segment(SEGMENT));
        assertTrue(firstTurnEnded.await(3, TimeUnit.SECONDS), "TTS 失败后应结算回答结束回调");
        assertEquals(List.of("start", "error:tts boom", "end"), order);

        sink.onNext(VadEvent.segment(SEGMENT));
        assertTrue(secondTurnEnded.await(3, TimeUnit.SECONDS), "第二回合应正常完成回答");
        assertEquals(List.of("start", "error:tts boom", "end", "start", "end"), order);
        assertNull(streamError.get(), "回合错误不得终止整条会话流");
        sink.onComplete();
        assertTrue(streamDone.await(3, TimeUnit.SECONDS));
    }

    private static Flow.Subscriber<byte[]> noopSubscriber(
            AtomicReference<Throwable> streamError, CountDownLatch streamDone) {
        return new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(byte[] item) {}

            @Override
            public void onError(Throwable throwable) {
                streamError.set(throwable);
                streamDone.countDown();
            }

            @Override
            public void onComplete() {
                streamDone.countDown();
            }
        };
    }

    private static AsrEngine fixedAsr(String text) {
        return new AsrEngine() {
            @Override
            public String transcribe(SpeechSegment segment) {
                return text;
            }

            @Override
            public String name() {
                return "fixed-asr";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    private static StreamingVadEngine scriptedVad(
            AtomicReference<Flow.Subscriber<? super VadEvent>> vadSinkRef,
            CountDownLatch vadSubscribed) {
        return new StreamingVadEngine() {
            @Override
            public Flow.Publisher<VadEvent> detectEvents(Flow.Publisher<byte[]> audioStream) {
                return subscriber -> {
                    subscriber.onSubscribe(FlowPublishers.EmptySubscription.INSTANCE);
                    vadSinkRef.set(subscriber);
                    vadSubscribed.countDown();
                };
            }

            @Override
            public Flow.Publisher<SpeechSegment> detect(Flow.Publisher<byte[]> a) {
                throw new UnsupportedOperationException();
            }

            @Override
            public int frameBytes() {
                return 640;
            }

            @Override
            public String name() {
                return "scripted-vad";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    private static StreamingLlmEngine echoLlm() {
        return new StreamingLlmEngine() {
            @Override
            public Flow.Publisher<TelaFatiEvent> chatStream(
                    String prompt, Map<String, Object> options) {
                return FlowPublishers.of(new LlmDeltaEvent(prompt == null ? "" : prompt));
            }

            @Override
            public String name() {
                return "echo-llm";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    private static StreamingTtsEngine pcmTts() {
        return new StreamingTtsEngine() {
            @Override
            public Flow.Publisher<byte[]> synthesizeStream(
                    String text, Map<String, Object> options) {
                return FlowPublishers.of(new byte[640]);
            }

            @Override
            public String name() {
                return "pcm-tts";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }
}
