package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.codec.Mp3Encoder;
import java.io.ByteArrayOutputStream;
import java.util.List;

/** 云端引擎测试共用的正弦 PCM、MP3 编码与 DFT 频谱主峰断言工具。 */
final class TestAudioFixtures {

    private TestAudioFixtures() {}

    static byte[] sinePcm(int sampleRate, double hz, double seconds) {
        int samples = (int) Math.round(sampleRate * seconds);
        short[] s = new short[samples];
        for (int i = 0; i < samples; i++) {
            s[i] = (short) (Math.sin(2 * Math.PI * hz * i / sampleRate) * 0.5 * 32767);
        }
        return Pcm16.fromShorts(s);
    }

    static byte[] mp3Of(byte[] pcm16Le, int sampleRate) {
        return Mp3Encoder.encodeAll(pcm16Le, sampleRate, 1, 96000);
    }

    static byte[] concat(List<byte[]> chunks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] c : chunks) out.writeBytes(c);
        return out.toByteArray();
    }

    static void assertDominantHz(
            byte[] pcm, int sampleRate, double expectedHz, double toleranceHz) {
        short[] s = Pcm16.toShorts(pcm);
        int n = s.length;
        double bestF = 0, bestP = -1;
        double lo = Math.max(20, expectedHz - 60);
        double hi = expectedHz + 60;
        for (double f = lo; f <= hi; f += 1.0) {
            double re = 0, im = 0;
            int from = n / 4, to = n * 3 / 4;
            for (int i = from; i < to; i++) {
                double ang = 2 * Math.PI * f * i / sampleRate;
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
                Math.abs(bestF - expectedHz) <= toleranceHz,
                "频谱主峰预期 " + expectedHz + "Hz±" + toleranceHz + "Hz，实测 " + bestF + "Hz");
    }
}
