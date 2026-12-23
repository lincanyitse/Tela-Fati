package io.github.lincanyitse.telafati.vad;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.EventType;
import io.github.lincanyitse.telafati.event.VadEvent;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class AdaptiveVadEngineTest {

    private static byte[] silence(int rate, int ms) {
        return new byte[rate * ms / 1000 * 2];
    }

    private static byte[] speechTone(int rate, int ms) {
        short[] s = new short[rate * ms / 1000];
        for (int i = 0; i < s.length; i++) {
            s[i] = (short) (Math.sin(2 * Math.PI * 300 * i / (double) rate) * 0.35 * 32767);
        }
        return Pcm16.fromShorts(s);
    }

    @Test
    void segmentsSpeechBetweenSilenceAndEmitsTimelyEvents() {
        AdaptiveVadEngine vad = new AdaptiveVadEngine(16000);
        byte[] input =
                concatAll(
                        silence(16000, 500),
                        speechTone(16000, 800),
                        silence(16000, 800),
                        speechTone(16000, 400),
                        silence(16000, 600));

        List<VadEvent> events =
                FlowCollectors.collectList(vad.detectEvents(FlowPublishers.of(input)));
        List<SpeechSegment> segments =
                events.stream()
                        .filter(e -> e.type() == EventType.SPEECH_SEGMENT)
                        .map(VadEvent::segment)
                        .toList();

        assertEquals(2, segments.size(), "expected two speech segments");
        assertTrue(events.stream().anyMatch(e -> e.type() == EventType.SPEECH_START));
        assertTrue(events.stream().anyMatch(e -> e.type() == EventType.SPEECH_END));

        long firstStartMs =
                events.stream()
                        .filter(e -> e.type() == EventType.SPEECH_START)
                        .findFirst()
                        .orElseThrow()
                        .timestamp()
                        .getEpochSecond();
        assertTrue(firstStartMs > 0);

        assertTrue(
                segments.get(0).startMs() >= 300 && segments.get(0).startMs() <= 650,
                "startMs with pre-speech padding near 500: " + segments.get(0).startMs());
        assertTrue(segments.get(0).endMs() > segments.get(0).startMs() + 600);
        assertTrue(
                segments.get(1).startMs() > segments.get(0).endMs() - 50,
                "segments ordered non-overlapping");

        // 非事件模式 detect(byte[]) 默认桥接一致
        List<SpeechSegment> direct = vad.detect(input);
        assertEquals(2, direct.size());
    }

    @Test
    void arbitraryChunkBoundariesAndShortClickRejection() {
        AdaptiveVadEngine vad = new AdaptiveVadEngine(16000);
        byte[] input =
                concatAll(
                        silence(16000, 200),
                        speechTone(16000, 30),
                        silence(16000, 400),
                        speechTone(16000, 300),
                        silence(16000, 600));
        // 模拟不规则网络分块切字节流
        List<byte[]> chunks = new ArrayList<>();
        int off = 0;
        int[] sizes = {37, 901, 5, 1600, 13, 250};
        int k = 0;
        while (off < input.length) {
            int len = Math.min(sizes[k++ % sizes.length], input.length - off);
            chunks.add(Arrays.copyOfRange(input, off, off + len));
            off += len;
        }
        List<SpeechSegment> segments =
                FlowCollectors.collectList(vad.detect(FlowPublishers.fromIterable(chunks)));
        assertEquals(1, segments.size(), "short 30ms click ignored, only 300ms utterance kept");
    }

    @Test
    void flushAtEndOfStreamEmitsUnfinishedSegment() {
        AdaptiveVadEngine vad = new AdaptiveVadEngine(16000);
        byte[] input = concatAll(silence(16000, 100), speechTone(16000, 400)); // 末尾没有静音
        List<byte[]> frames = PcmFrames.split(input, vad.frameBytes());
        List<SpeechSegment> segments =
                FlowCollectors.collectList(vad.detect(FlowPublishers.fromIterable(frames)));
        assertEquals(1, segments.size());
        assertTrue(segments.get(0).pcm().length > 0);
    }

    private static byte[] concatAll(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }
}
