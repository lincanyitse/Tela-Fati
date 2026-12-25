package io.github.lincanyitse.telafati.asr;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AsrEngineDefaultMethodsTest {

    private static final SpeechSegment SEG = new SpeechSegment(new byte[320], 16000, 0, 10);

    private static final class LegacyAsr implements AsrEngine {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public String transcribe(SpeechSegment segment) {
            calls.incrementAndGet();
            return "legacy:" + segment.pcm().length;
        }

        @Override
        public String name() {
            return "legacy-asr";
        }

        @Override
        public boolean isRunning() {
            return true;
        }

        @Override
        public void close() {}
    }

    @Test
    void defaultCancellableOverloadDelegatesToLegacyTranscribeEvenWhenCancelled() {
        LegacyAsr asr = new LegacyAsr();
        String out = asr.transcribe(SEG, Duration.ofMillis(1), () -> true);
        assertEquals("legacy:320", out);
        assertEquals(1, asr.calls.get(), "default 实现必须原样委托旧 transcribe(segment)");
    }

    @Test
    void defaultStreamingSessionCapabilityAndFactoryAreBackwardCompatible() {
        LegacyAsr asr = new LegacyAsr();
        assertFalse(asr.supportsStreamingSession());
        assertThrows(UnsupportedOperationException.class, () -> asr.openStreamingSession(e -> {}));
        assertThrows(
                UnsupportedOperationException.class,
                () -> asr.openStreamingSession(e -> {}, err -> {}));
    }

    @Test
    void streamingAsrEngineInheritsDefaultsWithoutChangingLegacyMethods() {
        AtomicInteger publisherCalls = new AtomicInteger();
        StreamingAsrEngine engine =
                new StreamingAsrEngine() {
                    @Override
                    public Flow.Publisher<TelaFatiEvent> transcribe(
                            Flow.Publisher<SpeechSegment> segments) {
                        publisherCalls.incrementAndGet();
                        return FlowPublishers.fromIterable(
                                List.of(
                                        TranscriptEvent.partialTranscript("你"),
                                        TranscriptEvent.finalTranscript("你好")));
                    }

                    @Override
                    public String name() {
                        return "legacy-streaming-asr";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };

        assertFalse(engine.supportsStreamingSession());
        assertEquals("legacy-streaming-asr", engine.name());
        assertEquals("你好", engine.transcribe(SEG));
        assertEquals(1, publisherCalls.get());
        assertEquals("你好", engine.transcribe(SEG, Duration.ofSeconds(1), null));
        assertEquals(2, publisherCalls.get());
    }
}
