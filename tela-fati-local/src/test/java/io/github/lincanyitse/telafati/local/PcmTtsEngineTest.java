package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.codec.Mp3Encoder;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

class PcmTtsEngineTest {

    /** 用自研 Mp3Encoder 模拟云端 MP3 TTS（如 Edge TTS 24kHz MP3），按不规则字节块吐出。 */
    private static StreamingTtsEngine fakeMp3Tts(int srcRate, double hz, double seconds) {
        byte[] pcm = new byte[(int) (srcRate * seconds) * 2];
        short[] s = new short[pcm.length / 2];
        for (int i = 0; i < s.length; i++)
            s[i] = (short) (Math.sin(2 * Math.PI * hz * i / srcRate) * 0.5 * 32767);
        byte[] mp3 = Mp3Encoder.encodeAll(Pcm16.fromShorts(s), srcRate, 1, 48000);

        return new StreamingTtsEngine() {
            @Override
            public Flow.Publisher<byte[]> synthesizeStream(
                    String text, Map<String, Object> options) {
                return subscriber -> {
                    subscriber.onSubscribe(
                            new Flow.Subscription() {
                                @Override
                                public void request(long n) {}

                                @Override
                                public void cancel() {}
                            });
                    int a = mp3.length / 3, b = mp3.length * 2 / 3;
                    subscriber.onNext(Arrays.copyOfRange(mp3, 0, a));
                    subscriber.onNext(Arrays.copyOfRange(mp3, a, b));
                    subscriber.onNext(Arrays.copyOfRange(mp3, b, mp3.length));
                    subscriber.onComplete();
                };
            }

            @Override
            public String outputEncoding() {
                return "mp3";
            }

            @Override
            public int outputSampleRate() {
                return srcRate;
            }

            @Override
            public String name() {
                return "fake-mp3-tts";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    @Test
    void convertsMp3TtsToPcmAtRequestedSampleRate() {
        try (StreamingTtsEngine tts = new PcmTtsEngine(fakeMp3Tts(24000, 300.0, 0.5), 16000)) {
            assertEquals("pcm16", tts.outputEncoding());
            assertEquals(16000, tts.outputSampleRate());

            byte[] pcm = tts.synthesize("你好，世界", Map.of());
            int samples = pcm.length / 2;
            assertTrue(
                    samples > 7000 && samples < 9500,
                    "0.5s at 16kHz expected ~8000 samples, got " + samples);

            // 频谱主峰应仍在 300Hz 附近
            short[] s = Pcm16.toShorts(pcm);
            double bestF = 0, bestP = -1;
            for (double f = 240; f <= 360; f += 1.0) {
                double re = 0, im = 0;
                int from = samples / 4, to = samples * 3 / 4;
                for (int i = from; i < to; i++) {
                    double ang = 2 * Math.PI * f * i / 16000;
                    re += s[i] * Math.cos(ang);
                    im -= s[i] * Math.sin(ang);
                }
                double p = re * re + im * im;
                if (p > bestP) {
                    bestP = p;
                    bestF = f;
                }
            }
            assertTrue(
                    Math.abs(bestF - 300.0) < 3.0,
                    "TTS pitch preserved after MP3 decode + soxr: peak=" + bestF);
        }
    }

    @Test
    void resamplesPcmTtsBetweenRates() {
        StreamingTtsEngine pcmTts =
                new StreamingTtsEngine() {
                    @Override
                    public Flow.Publisher<byte[]> synthesizeStream(
                            String text, Map<String, Object> options) {
                        byte[] chunk = new byte[44100 * 2]; // 1s 44.1k mono
                        return FlowPublishers.of(chunk);
                    }

                    @Override
                    public String outputEncoding() {
                        return "pcm16";
                    }

                    @Override
                    public int outputSampleRate() {
                        return 44100;
                    }

                    @Override
                    public String name() {
                        return "fake-pcm-44k";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };
        try (StreamingTtsEngine adapted = new PcmTtsEngine(pcmTts, 24000)) {
            byte[] out = adapted.synthesize("test", Map.of());
            assertTrue(
                    Math.abs(out.length / 2 - 24000) < 240,
                    "44.1k -> 24k resample sample count: " + (out.length / 2));
        }
    }
}
