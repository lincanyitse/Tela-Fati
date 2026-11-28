package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.VadEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoicePipelineBargeInTest {

    private static final SpeechSegment SEGMENT =
            new SpeechSegment(new byte[640], 16000, 0, 20);

    /** 按脚本发事件:段1 → 等首轮首块音频 → SPEECH_START(打断) → 段2 → 完成。 */
    private static final class ScriptedVad implements StreamingVadEngine {
        final CountDownLatch firstChunk = new CountDownLatch(1);

        @Override
        public Flow.Publisher<VadEvent> detectEvents(Flow.Publisher<byte[]> audioStream) {
            return subscriber -> {
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override
                    public void request(long n) {
                    }

                    @Override
                    public void cancel() {
                    }
                });
                Thread driver = new Thread(() -> {
                    try {
                        subscriber.onNext(VadEvent.segment(SEGMENT));
                        if (!firstChunk.await(10, TimeUnit.SECONDS)) {
                            subscriber.onError(new IllegalStateException("首轮音频未到达"));
                            return;
                        }
                        subscriber.onNext(VadEvent.speechStart());
                        subscriber.onNext(VadEvent.segment(SEGMENT));
                        subscriber.onComplete();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                driver.setDaemon(true);
                driver.start();
            };
        }

        @Override
        public Flow.Publisher<SpeechSegment> detect(Flow.Publisher<byte[]> audioStream) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int frameBytes() {
            return 640;
        }

        @Override
        public List<SpeechSegment> detect(byte[] pcm) {
            return List.of();
        }

        @Override
        public String name() {
            return "fake-vad";
        }

        @Override
        public boolean isRunning() {
            return true;
        }

        @Override
        public void close() {
        }
    }

    private static final class FakeAsr implements AsrEngine {
        @Override
        public String transcribe(SpeechSegment segment) {
            return "第一句。";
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
        public void close() {
        }
    }

    private static final class FakeLlm implements StreamingLlmEngine {
        @Override
        public Flow.Publisher<TelaFatiEvent> chatStream(String prompt, Map<String, Object> options) {
            // 与真实 HTTP 引擎一致:异步发射,避免阻塞 VAD 事件线程
            return subscriber -> {
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override
                    public void request(long n) {
                    }

                    @Override
                    public void cancel() {
                    }
                });
                Thread emitter = new Thread(() -> {
                    subscriber.onNext(new LlmDeltaEvent("回答。"));
                    subscriber.onComplete();
                });
                emitter.setDaemon(true);
                emitter.start();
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
        public void close() {
        }
    }

    /** 每轮合成发 3 块;首轮发完第 1 块后暂停,等打断发生再继续(后续块应被丢弃)。 */
    private static final class ScriptedTts implements StreamingTtsEngine {
        final CountDownLatch bargeHappened = new CountDownLatch(1);
        final CountDownLatch firstChunk;
        final AtomicInteger rounds = new AtomicInteger();

        ScriptedTts(CountDownLatch firstChunk) {
            this.firstChunk = firstChunk;
        }

        @Override
        public Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options) {
            int round = rounds.getAndIncrement();
            return subscriber -> {
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override
                    public void request(long n) {
                    }

                    @Override
                    public void cancel() {
                    }
                });
                Thread emitter = new Thread(() -> {
                    try {
                        subscriber.onNext(new byte[100]);
                        if (round == 0) {
                            firstChunk.countDown();
                            if (!bargeHappened.await(10, TimeUnit.SECONDS)) {
                                subscriber.onError(new IllegalStateException("打断未发生"));
                                return;
                            }
                        }
                        subscriber.onNext(new byte[100]);
                        subscriber.onNext(new byte[100]);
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
        public byte[] synthesize(String text, Map<String, Object> options) {
            return new byte[0];
        }

        @Override
        public String name() {
            return "fake-tts";
        }

        @Override
        public boolean isRunning() {
            return true;
        }

        @Override
        public void close() {
        }
    }

    private final ScriptedVad vad = new ScriptedVad();

    @Test
    void bargeInTruncatesResponseAndNextTurnProceeds() throws Exception {
        ScriptedTts tts = new ScriptedTts(vad.firstChunk);
        VoicePipeline voice = new VoicePipeline(vad, new FakeAsr(), new FakeLlm(), tts);

        AtomicInteger bargeCount = new AtomicInteger();
        List<String> texts = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<byte[]> chunks = new java.util.concurrent.CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger errors = new AtomicInteger();

        voice.listenAndRespond(subscriber -> {
                    subscriber.onSubscribe(new Flow.Subscription() {
                        @Override
                        public void request(long n) {
                        }

                        @Override
                        public void cancel() {
                        }
                    });
                    subscriber.onNext(new byte[0]);
                },
                new VoicePipeline.Callbacks(
                        text -> texts.add(text),
                        () -> {
                            bargeCount.incrementAndGet();
                            tts.bargeHappened.countDown();
                        }))
                .subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(byte[] item) {
                        chunks.add(item);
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

        assertTrue(done.await(15, TimeUnit.SECONDS), "双工会话未在超时内完成");
        assertEquals(0, errors.get());
        assertEquals(1, bargeCount.get());
        assertEquals(2, texts.size());
        // 首轮整句在打断时被丢弃(句级合成,收集完成前不打断不下发),次轮 3 块完整到达
        assertEquals(3, chunks.size());
    }
}
