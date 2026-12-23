package io.github.lincanyitse.telafati.codec;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class Mp3CodecTest {

    private static byte[] sine(double hz, double seconds, int rate, int channels) {
        int frames = (int) (rate * seconds);
        short[] s = new short[frames * channels];
        for (int i = 0; i < frames; i++) {
            short v = (short) (Math.sin(2 * Math.PI * hz * i / rate) * 0.5 * 32767);
            for (int c = 0; c < channels; c++) s[i * channels + c] = v;
        }
        return Pcm16.fromShorts(s);
    }

    @Test
    void mp3MonoStreamEncodeDecodeWithTinyNetworkChunks() {
        int rate = 16000;
        byte[] pcm = sine(440, 1.0, rate, 1);

        byte[] mp3;
        try (Mp3Encoder enc = Mp3Encoder.builder(rate, 1).bitrate(48000).build()) {
            assertTrue(enc.frameBytes() > 0);
            // 非帧对齐的奇奇怪怪分块喂入流式接口
            List<byte[]> chunks = new ArrayList<>();
            int off = 0;
            int[] sizes = {37, 1000, 23, 640, 7, 2048, 129};
            int i = 0;
            while (off < pcm.length) {
                int len = Math.min(sizes[i++ % sizes.length], pcm.length - off);
                chunks.add(Arrays.copyOfRange(pcm, off, off + len));
                off += len;
            }
            List<byte[]> encodedChunks =
                    FlowCollectors.collectList(enc.encode(FlowPublishers.fromIterable(chunks)));
            mp3 = concat(encodedChunks);
        }
        assertTrue(mp3.length > 1000, "mp3 bytes=" + mp3.length);

        PcmAudio decoded;
        try (Mp3Decoder dec = new Mp3Decoder()) {
            List<byte[]> pieces = new ArrayList<>();
            int pos = 0;
            int k = 1;
            while (pos < mp3.length) {
                int len = Math.min(((pos * 7) % 53) + k % 5 + 1, mp3.length - pos);
                pieces.add(dec.decode(Arrays.copyOfRange(mp3, pos, pos + len)));
                pos += len;
            }
            pieces.add(dec.finish());
            assertEquals(16000, dec.sampleRate(), "decoder auto sample rate");
            assertEquals(1, dec.channels(), "decoder auto channels");
            assertTrue(dec.hasOutput());
            byte[] all = concat(pieces);
            decoded = new PcmAudio(all, dec.sampleRate(), dec.channels());
        }

        int samples = decoded.pcm().length / 2;
        // LAME lookahead + MPEG2 frame 长度(~1152) 容差：解码时长应在 0.95s ~ 1.1s 之间
        assertTrue(samples > 15000 && samples < 17600, "decoded samples=" + samples);

        // 跳过编码延迟与尾部补零：取中段 50% 样本做 DFT 频谱主峰检测（对量化噪声不敏感）
        short[] s = Pcm16.toShorts(decoded.pcm());
        int from = s.length / 4;
        int to = (3 * s.length) / 4;
        double bestFreq = dominantFrequencyHz(s, from, to, rate, 380, 500, 0.5);
        assertTrue(Math.abs(bestFreq - 440.0) < 3.0, "decoded spectral peak freq=" + bestFreq);
    }

    static double dominantFrequencyHz(
            short[] samples,
            int from,
            int to,
            int rate,
            double minHz,
            double maxHz,
            double stepHz) {
        double bestF = minHz;
        double bestPower = -1;
        for (double f = minHz; f <= maxHz; f += stepHz) {
            double omega = 2.0 * Math.PI * f / rate;
            double re = 0, im = 0;
            for (int i = from; i < to; i++) {
                double w = 0.5 - 0.5 * Math.cos(2 * Math.PI * (i - from) / (to - from));
                double v = samples[i] * w;
                double angle = omega * i;
                re += v * Math.cos(angle);
                im -= v * Math.sin(angle);
            }
            double p = re * re + im * im;
            if (p > bestPower) {
                bestPower = p;
                bestF = f;
            }
        }
        return bestF;
    }

    @Test
    void mp3StereoDecodeAllAndId3HeaderSkip() {
        byte[] pcm = sine(300, 0.3, 44100, 2);
        byte[] mp3 = Mp3Encoder.encodeAll(pcm, 44100, 2, 128000);

        PcmAudio d = Mp3Decoder.decodeAll(mp3);
        assertEquals(44100, d.sampleRate());
        assertEquals(2, d.channels());
        assertTrue(d.pcm().length > 44100 * 2 * 2 * 0.2);

        // 手工加 ID3v2 标签再解码：解码器应自动跳过标签找到 MP3 同步头
        try (Mp3Encoder enc = new Mp3Encoder(44100, 2, 128000)) {
            byte[] id3 = enc.id3v2Header();
            assertTrue(
                    id3.length >= 10 && id3[0] == 'I' && id3[1] == 'D' && id3[2] == '3',
                    "ID3v2 header");
            byte[] withTag = new byte[id3.length + mp3.length];
            System.arraycopy(id3, 0, withTag, 0, id3.length);
            System.arraycopy(mp3, 0, withTag, id3.length, mp3.length);
            PcmAudio d2 = Mp3Decoder.decodeAll(withTag);
            assertEquals(44100, d2.sampleRate());
            assertEquals(2, d2.channels());
        }

        assertThrows(
                AudioCodecException.class, () -> Mp3Decoder.decodeAll(new byte[] {1, 2, 3, 4, 5}));
    }

    @Test
    void mp3VbrAndLameOutSampleRateResample() {
        byte[] pcm24 = sine(500, 0.4, 24000, 1);
        try (Mp3Encoder enc =
                Mp3Encoder.builder(24000, 1).vbr(true).vbrQuality(4).outSampleRate(16000).build()) {
            assertEquals(16000, enc.sampleRate());
            byte[] body = enc.encode(pcm24);
            byte[] tail = enc.flush();
            assertEquals(0, enc.flush().length, "second flush returns empty");
            assertThrows(IllegalStateException.class, () -> enc.encode(pcm24));
            byte[] all = concat(List.of(body, tail));
            PcmAudio d = Mp3Decoder.decodeAll(all);
            assertEquals(16000, d.sampleRate(), "LAME internal resampled 24k->16k");
        }
    }

    private static byte[] concat(List<byte[]> parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }
}
