package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.VadEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class VoicePipelineBargeInTest {

    private static final SpeechSegment SEGMENT = new SpeechSegment(new byte[640], 16000, 0, 20);

    @Test
    void bargeInDropsStaleChunksFiresCallbacksOnceAndCompletes() throws Exception {
        AtomicReference<Flow.Subscriber<? super VadEvent>> vadSinkRef = new AtomicReference<>();
        CountDownLatch vadSubscribed = new CountDownLatch(1);
        StreamingVadEngine vad =
                new StreamingVadEngine() {
                    @Override
                    public Flow.Publisher<VadEvent> detectEvents(
                            Flow.Publisher<byte[]> audioStream) {
                        return subscriber -> {
                            subscriber.onSubscribe(
                                    new Flow.Subscription() {
                                        @Override
                                        public void request(long n) {}

                                        @Override
                                        public void cancel() {}
                                    });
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

        AsrEngine asr =
                new AsrEngine() {
                    int idx = 0;

                    @Override
                    public synchronized String transcribe(SpeechSegment segment) {
                        return "第" + (++idx) + "轮。";
                    }

                    @Override
                    public String name() {
                        return "fake-asr";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };

        StreamingLlmEngine llm =
                new StreamingLlmEngine() {
                    @Override
                    public Flow.Publisher<TelaFatiEvent> chatStream(
                            String prompt, Map<String, Object> options) {
                        return subscriber -> {
                            subscriber.onSubscribe(
                                    new Flow.Subscription() {
                                        @Override
                                        public void request(long n) {}

                                        @Override
                                        public void cancel() {}
                                    });
                            Thread t =
                                    new Thread(() -> {
                                        subscriber.onNext(new LlmDeltaEvent("回答。"));
                                        subscriber.onComplete();
                                    });
                            t.setDaemon(true);
                            t.start();
                        };
                    }

                    @Override
                    public String name() {
                        return "fake-llm";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };

        AtomicInteger rounds = new AtomicInteger();
        CountDownLatch firstChunkSent = new CountDownLatch(1);
        CountDownLatch bargeHappened = new CountDownLatch(1);

        StreamingTtsEngine tts =
                new StreamingTtsEngine() {
                    @Override
                    public Flow.Publisher<byte[]> synthesizeStream(
                            String text, Map<String, Object> options) {
                        int round = rounds.getAndIncrement();
                        return subscriber -> {
                            subscriber.onSubscribe(
                                    new Flow.Subscription() {
                                        private volatile boolean cancelled;

                                        @Override
                                        public void request(long n) {}

                                        @Override
                                        public void cancel() {
                                            cancelled = true;
                                        }
                                    });
                            Thread emitter =
                                    new Thread(() -> {
                                        try {
                                            Thread.sleep(40);
                                            subscriber.onNext(
                                                    ("R" + round + "-1")
                                                            .getBytes(StandardCharsets.UTF_8));
                                            if (round == 0) {
                                                firstChunkSent.countDown();
                                                // 模拟打断后底层合成器迟到吐块：这些块不应到达下游（订阅 cancel 后也不会发）
                                                bargeHappened.await(5, TimeUnit.SECONDS);
                                            }
                                            Thread.sleep(20);
                                            subscriber.onNext(
                                                    ("R" + round + "-2")
                                                            .getBytes(StandardCharsets.UTF_8));
                                            subscriber.onComplete();
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                        }
                                    });
                            emitter.setDaemon(true);
                            emitter.start();
                        };
                    }

                    @Override
                    public String name() {
                        return "scripted-tts";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };

        VoicePipeline pipeline = new VoicePipeline(vad, asr, llm, tts);
        List<String> texts = new CopyOnWriteArrayList<>();
        List<String> receivedChunks = new CopyOnWriteArrayList<>();
        AtomicInteger bargeCount = new AtomicInteger();
        AtomicInteger responseStarts = new AtomicInteger();
        AtomicInteger responseEnds = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger errors = new AtomicInteger();

        pipeline.listenAndRespond(
                        subscriber -> {
                            subscriber.onSubscribe(
                                    new Flow.Subscription() {
                                        @Override
                                        public void request(long n) {}

                                        @Override
                                        public void cancel() {}
                                    });
                        },
                        new VoicePipeline.Callbacks(
                                text -> texts.add(text),
                                () -> {
                                    bargeCount.incrementAndGet();
                                    bargeHappened.countDown();
                                },
                                null,
                                null,
                                responseStarts::incrementAndGet,
                                responseEnds::incrementAndGet))
                .subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(byte[] chunk) {
                                receivedChunks.add(new String(chunk, StandardCharsets.UTF_8));
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                errors.incrementAndGet();
                                done.countDown();
                            }

                            @Override
                            public void onComplete() {
                                done.countDown();
                            }
                        });

        assertTrue(vadSubscribed.await(5, TimeUnit.SECONDS));
        Flow.Subscriber<? super VadEvent> sink = vadSinkRef.get();
        // 段1触发第1轮回答；等首块音频到达后 SPEECH_START 打断；再给段2；最后结束流
        Thread driver =
                new Thread(() -> {
                    try {
                        sink.onNext(VadEvent.segment(SEGMENT));
                        if (!firstChunkSent.await(5, TimeUnit.SECONDS)) return;
                        Thread.sleep(80); // 确保首块已 emit 到下游
                        sink.onNext(VadEvent.speechStart());
                        Thread.sleep(60);
                        sink.onNext(VadEvent.segment(SEGMENT));
                        Thread.sleep(400);
                        sink.onComplete();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        driver.setDaemon(true);
        driver.start();

        assertTrue(done.await(10, TimeUnit.SECONDS), "双工会话未在超时内完成");
        assertEquals(0, errors.get(), "不应产生错误");
        assertEquals(1, bargeCount.get(), "打断回调一次");
        assertEquals(2, texts.size(), "两轮用户话语");
        assertEquals(2, responseStarts.get(), "两轮回答开始回调各一次");
        assertEquals(2, responseEnds.get(), "两轮回答结束回调严格各一次（打断不重复触发 End）");
        assertEquals(List.of("R1-1", "R1-2"), receivedChunks, "句级原子下发：打断的当前句未发部分丢弃，次轮完整到达");
    }
}
