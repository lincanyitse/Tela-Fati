package io.github.lincanyitse.telafati.audio;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AudioAndFlowTest {

    @TempDir Path tempDir;

    @Test
    void pcm16RoundTripAndDownmix() {
        byte[] pcm =
                new byte[] {
                    0, 0, (byte) 0xFF, 0x7F, 0, (byte) 0x80, 10, 0, (byte) 0xF6, (byte) 0xFF
                };
        short[] s = Pcm16.toShorts(pcm);
        assertArrayEquals(new short[] {0, 32767, -32768, 10, -10}, s);
        assertArrayEquals(pcm, Pcm16.fromShorts(s));

        byte[] stereo = Pcm16.fromShorts(new short[] {1000, -1000, 3000, 1000});
        byte[] mono = Pcm16.downmixToMono(stereo, 2);
        assertArrayEquals(new short[] {0, 2000}, Pcm16.toShorts(mono));

        float[] f = Pcm16.toFloats(Pcm16.fromFloats(new float[] {-1f, 0f, 1f}));
        assertEquals(-1f, f[0], 0.001f);
        assertEquals(0f, f[1], 0.001f);
        assertEquals(1f, f[2], 0.001f);
    }

    @Test
    void wavWriteReadAndFloat32AndOddChunkPadding() throws IOException {
        byte[] pcm = Pcm16.fromShorts(new short[] {100, -200, 300, -400});
        Path p = tempDir.resolve("a.wav");
        WavFile.write(p, pcm, 16000, 1);
        WavFile.WavData d = WavFile.read(p);
        assertEquals(16000, d.sampleRate());
        assertEquals(1, d.channels());
        assertArrayEquals(pcm, d.pcm());

        // Build float32 stereo WAV with odd-sized LIST chunk before data to exercise chunk padding
        byte[] flt =
                ByteBuffer.allocate(16)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putFloat(1.0f)
                        .putFloat(-1.0f)
                        .putFloat(0.5f)
                        .putFloat(-0.5f)
                        .array();
        int riffLen = 4 + (8 + 16) + (8 + 3 + 1) + (8 + flt.length);
        ByteBuffer w = ByteBuffer.allocate(8 + riffLen).order(ByteOrder.LITTLE_ENDIAN);
        w.put("RIFF".getBytes()).putInt(riffLen).put("WAVE".getBytes());
        w.put("fmt ".getBytes())
                .putInt(16)
                .putShort((short) 3)
                .putShort((short) 2)
                .putInt(24000)
                .putInt(24000 * 8)
                .putShort((short) 8)
                .putShort((short) 32);
        w.put("LIST".getBytes()).putInt(3).put(new byte[] {'a', 'b', 'c'}).put((byte) 0);
        w.put("data".getBytes()).putInt(flt.length).put(flt);
        WavFile.WavData parsed = WavFile.parse(w.array());
        assertEquals(24000, parsed.sampleRate());
        assertEquals(2, parsed.channels());
        assertEquals(2, parsed.monoPcm().length / 2);
    }

    @Test
    void flowPublishersRespectDemandAndCancel() {
        List<Integer> got = new ArrayList<>();
        int[] completeCount = {0};
        FlowPublishers.fromIterable(List.of(1, 2, 3, 4, 5))
                .subscribe(
                        new Flow.Subscriber<>() {
                            Flow.Subscription sub;

                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                this.sub = subscription;
                                subscription.request(2);
                            }

                            @Override
                            public void onNext(Integer item) {
                                got.add(item);
                                if (item == 3) sub.cancel();
                                else sub.request(1);
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                fail(throwable);
                            }

                            @Override
                            public void onComplete() {
                                completeCount[0]++;
                            }
                        });
        assertEquals(List.of(1, 2, 3), got);
        assertEquals(0, completeCount[0], "cancelled subscription must not complete");
    }

    @Test
    void flowPublishersMapTransformsAndPropagatesError() {
        List<String> got =
                FlowCollectors.collectList(
                        FlowPublishers.map(FlowPublishers.of(1, 2, 3), n -> "v" + n));
        assertEquals(List.of("v1", "v2", "v3"), got);

        assertThrows(
                CompletionException.class,
                () ->
                        FlowCollectors.collectList(
                                FlowPublishers.map(
                                        FlowPublishers.of(1, 2),
                                        n -> {
                                            throw new IllegalStateException("boom");
                                        })));
    }
}
