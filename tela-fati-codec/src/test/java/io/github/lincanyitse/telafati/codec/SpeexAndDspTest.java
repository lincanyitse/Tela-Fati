package io.github.lincanyitse.telafati.codec;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SpeexAndDspTest {

    private static byte[] tone(int rate, int samples, double hz) {
        short[] s = new short[samples];
        for (int i = 0; i < samples; i++) {
            s[i] = (short) (Math.sin(2 * Math.PI * hz * i / rate) * 0.4 * 32767);
        }
        return Pcm16.fromShorts(s);
    }

    @Test
    void speexNbWbUwbRoundTrip() {
        for (int rate : new int[] {8000, 16000, 32000}) {
            try (SpeexEncoder enc = SpeexEncoder.builder(rate).quality(7).denoise(true).build();
                    SpeexDecoder dec = new SpeexDecoder(rate)) {
                assertEquals(rate * 20 / 1000, enc.frameSamples());
                int expectedSamples = enc.frameSamples();
                double energySum = 0;
                for (int i = 0; i < 30; i++) {
                    byte[] pcm = tone(rate, expectedSamples, 400);
                    byte[] pkt = enc.encodeFrame(pcm);
                    assertTrue(pkt.length > 0 && pkt.length < 200);
                    byte[] out = dec.decodePacket(pkt);
                    assertEquals(expectedSamples * 2, out.length);
                    short[] s = Pcm16.toShorts(out);
                    for (short v : s) energySum += (double) v * v / (s.length * 32768.0 * 32768.0);
                }
                assertTrue(
                        energySum / 30.0 > 0.005,
                        "Speex decoded energy too low at " + rate + ": " + energySum / 30.0);
            }
        }
    }

    @Test
    void speexLengthHeaderCompatibilityAndHeaderPacket() {
        int rate = 16000;
        try (SpeexEncoder enc = SpeexEncoder.builder(rate).lengthHeader(true).build();
                SpeexDecoder autoDec = new SpeexDecoder(rate, false, true)) {
            List<byte[]> frames = new ArrayList<>();
            int fb = enc.frameBytes();
            byte[] pcm = tone(rate, enc.frameSamples() * 25, 300);
            for (int o = 0; o + fb <= pcm.length; o += fb) {
                frames.add(Arrays.copyOfRange(pcm, o, o + fb));
            }
            List<byte[]> packets =
                    FlowCollectors.collectList(enc.encode(FlowPublishers.fromIterable(frames)));
            assertEquals(25, packets.size());
            for (byte[] pkt : packets) {
                assertEquals(pkt[0] & 0xFF, pkt.length - 1, "length prefix");
                byte[] out = autoDec.decodePacket(pkt);
                assertEquals(enc.frameSamples() * 2, out.length);
            }
            byte[] hdr = enc.headerPacket();
            assertTrue(hdr.length > 0);
            assertEquals("Speex   ", new String(hdr, 0, 8, StandardCharsets.US_ASCII));
        }
    }

    @Test
    void resamplerSoxrStreamChunksMatchFrequencyAndSpeexDspBackendWorks() {
        int from = 24000, to = 16000;
        short[] sine = new short[from * 2];
        for (int i = 0; i < sine.length; i++)
            sine[i] = (short) (Math.sin(2 * Math.PI * 1000.0 * i / from) * 0.5 * 32767);
        byte[] pcm = Pcm16.fromShorts(sine);

        byte[] oneShot = AudioResampler.resample(pcm, from, to);
        assertEquals(
                16000 * 2, oneShot.length / 2, "2s at 16kHz = 32000 samples (soxr flush complete)");
        assertTrue(frequencyErrorPpm(oneShot, to, 1000.0) < 0.005, "one-shot freq accuracy");

        try (AudioResampler rs = new AudioResampler(from, to, 1)) {
            assertEquals(ResampleBackend.SOXR, rs.backend(), "default backend is libsoxr");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int[] sizes = {634, 2048, 192, 4066, 1022};
            int pos = 0, i = 0;
            while (pos < pcm.length) {
                int len = Math.min(sizes[i++ % sizes.length], pcm.length - pos);
                out.writeBytes(rs.process(Arrays.copyOfRange(pcm, pos, pos + len)));
                pos += len;
            }
            out.writeBytes(rs.flush());
            byte[] streamed = out.toByteArray();
            assertTrue(
                    Math.abs(streamed.length - oneShot.length) <= 64,
                    "streaming chunk sizes should not change duration much: streamed="
                            + streamed.length
                            + " oneshot="
                            + oneShot.length);
            assertTrue(frequencyErrorPpm(streamed, to, 1000.0) < 0.005, "streamed freq accuracy");
            rs.reset();
            assertTrue(rs.process(pcm).length > 0);
        }

        try (AudioResampler spx = new AudioResampler(from, to, 1, ResampleBackend.SPEEXDSP, -1)) {
            assertEquals(ResampleBackend.SPEEXDSP, spx.backend());
            byte[] a = spx.process(pcm);
            byte[] b = spx.flush();
            assertTrue(a.length + b.length > 31000 * 2 && a.length + b.length < 33000 * 2);
        }
    }

    @Test
    void pcmPreprocessorSuppressesStationaryNoiseAndBuffersPartialFrames() {
        int rate = 16000;
        try (PcmPreprocessor pp =
                PcmPreprocessor.builder(rate).denoise(true).frameDurationMs(10).build()) {
            assertEquals(160, pp.frameSamples());
            int totalOutSamples = 0;
            double firstHalfEnergy = 0, secondHalfEnergy = 0;
            int firstHalfCount = 0, secondHalfCount = 0;
            Random rnd = new Random(42);
            int inSamplesTotal = 0;

            for (int chunkIdx = 0; chunkIdx < 200; chunkIdx++) {
                int n = chunkIdx % 2 == 0 ? 230 : 90; // 非帧整数倍输入
                byte[] pcm = new byte[n * 2];
                for (int i = 0; i < n; i++) {
                    short v = (short) (rnd.nextGaussian() * 2500);
                    pcm[2 * i] = (byte) (v & 0xFF);
                    pcm[2 * i + 1] = (byte) ((v >> 8) & 0xFF);
                }
                byte[] out = pp.process(pcm);
                inSamplesTotal += n;
                int outN = out.length / 2;
                totalOutSamples += outN;
                assertEquals(0, outN % 160, "output always whole 10ms frames");
                short[] s = Pcm16.toShorts(out);
                for (short v : s) {
                    double e = (double) v * v;
                    if (firstHalfCount + secondHalfCount < 160 * 50) {
                        firstHalfEnergy += e;
                        firstHalfCount++;
                    } else {
                        secondHalfEnergy += e;
                        secondHalfCount++;
                    }
                }
            }
            assertTrue(
                    inSamplesTotal - totalOutSamples >= 0 && inSamplesTotal - totalOutSamples < 160,
                    "at most one partial frame buffered");
            double rms1 = Math.sqrt(firstHalfEnergy / Math.max(1, firstHalfCount));
            double rms2 = Math.sqrt(secondHalfEnergy / Math.max(1, secondHalfCount));
            assertTrue(
                    rms2 < rms1 * 0.85,
                    "SpeexDSP denoise should reduce stationary noise over time: "
                            + rms1
                            + " -> "
                            + rms2);
        }
    }

    private static double frequencyErrorPpm(byte[] pcm, int rate, double expectedHz) {
        short[] s = Pcm16.toShorts(pcm);
        int from = 2000;
        int to = s.length - 2000;
        int zc = 0, prev = 0;
        for (int i = from; i < to; i++) {
            int v = s[i];
            if (v != 0) {
                if (prev != 0 && ((v > 0) != (prev > 0))) zc++;
                prev = v;
            }
        }
        double freq = (double) zc / 2.0 / ((double) (to - from) / rate);
        return Math.abs(freq - expectedHz) / expectedHz;
    }
}
