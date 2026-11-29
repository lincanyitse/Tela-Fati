package io.github.lincanyitse.telafati.codec;

import club.minnced.opus.util.OpusLibrary;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpusRoundTripTest {

    private static final int RATE = 48000;

    @BeforeAll
    static void assumeNativeSupported() {
        // opus-java-natives 1.1.1 无 darwin-aarch64(Apple Silicon),该平台跳过
        Assumptions.assumeTrue(OpusLibrary.isSupportedPlatform(),
                "libopus native 不支持当前平台,跳过 Opus 测试");
    }

    @Test
    void frameDurationOverloadProduces60msFrames() {
        // xiaozhi 设备协议:24kHz 60ms 帧 = 2880 字节
        try (OpusEncoder encoder = new OpusEncoder(24000, 1, 24000, 60);
             OpusDecoder decoder = new OpusDecoder(24000, 1)) {
            assertEquals(60, encoder.frameDurationMs());
            assertEquals(2880, encoder.frameBytes());
            byte[] pcm = new byte[24000 * 2];   // 1 秒,整段喂入由编码器内部切帧
            List<byte[]> packets = FlowCollectors.collectList(
                    encoder.encode(FlowPublishers.fromIterable(List.of(pcm))));
            // 1s / 60ms = 16 整帧 + 余量补零 1 帧
            assertEquals(17, packets.size());
            List<byte[]> frames = FlowCollectors.collectList(
                    decoder.decode(FlowPublishers.fromIterable(packets)));
            int decodedSamples = frames.stream().mapToInt(f -> f.length / 2).sum();
            assertTrue(Math.abs(decodedSamples - 24000) < 24000 * 60 / 1000 * 4,
                    "decoded=" + decodedSamples);
        }
    }

    @Test
    void encodeDecodeRoundTrip() {        byte[] pcm = sinePcm(440, 1.0);
        try (OpusEncoder encoder = new OpusEncoder(RATE, 1, 32000);
             OpusDecoder decoder = new OpusDecoder(RATE, 1)) {
            List<byte[]> packets = FlowCollectors.collectList(
                    encoder.encode(FlowPublishers.fromIterable(PcmFrames.split(pcm, encoder.frameBytes()))));
            assertEquals(50, packets.size());          // 1 秒 = 50 × 20ms
            assertTrue(packets.stream().allMatch(p -> p.length > 0 && p.length < 4000));

            List<byte[]> frames = FlowCollectors.collectList(
                    decoder.decode(FlowPublishers.fromIterable(packets)));
            int decodedSamples = frames.stream().mapToInt(f -> f.length / 2).sum();
            // 允许编码器 lookahead 带来的少量偏差
            assertTrue(Math.abs(decodedSamples - RATE) < RATE * 20 / 1000 * 4,
                    "decoded=" + decodedSamples);

            byte[] decoded = concat(frames);
            double rms = rms(decoded);
            assertTrue(rms > 0.2, "decoded RMS 过低: " + rms);   // 正弦应保有能量
            int crossings = zeroCrossings(decoded);
            assertTrue(crossings > 800 && crossings < 960,     // 约 880 = 2×440Hz
                    "zeroCrossings=" + crossings);
        }
    }

    @Test
    void oggWriterProducesValidHeader() throws Exception {
        try (OpusEncoder encoder = new OpusEncoder(RATE, 1, 32000)) {
            List<byte[]> packets = FlowCollectors.collectList(encoder.encode(
                    FlowPublishers.fromIterable(PcmFrames.split(sinePcm(440, 0.2), encoder.frameBytes()))));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            OggOpusWriter.write(out, packets, 1);
            byte[] ogg = out.toByteArray();
            assertEquals('O', ogg[0]);
            assertEquals('g', ogg[1]);
            assertEquals('g', ogg[2]);
            assertEquals('S', ogg[3]);
            // OpusHead 位于首个页头（27 字节头 + 1 字节 lacing）之后
            String head = new String(ogg, 28, 8, java.nio.charset.StandardCharsets.US_ASCII);
            assertEquals("OpusHead", head);
            // CRC 字段非零
            assertTrue(ogg[22] != 0 || ogg[23] != 0 || ogg[24] != 0 || ogg[25] != 0);
            // 末页带 EOS 标志
            int lastOggS = -1;
            for (int i = 0; i + 4 <= ogg.length; i++) {
                if (ogg[i] == 'O' && ogg[i + 1] == 'g' && ogg[i + 2] == 'g' && ogg[i + 3] == 'S') {
                    lastOggS = i;
                }
            }
            assertTrue(lastOggS > 0);
            assertEquals(4, ogg[lastOggS + 5] & 4);
        }
    }

    private static byte[] sinePcm(double freq, double seconds) {
        int samples = (int) (RATE * seconds);
        byte[] pcm = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            int v = (int) (Math.sin(2 * Math.PI * freq * i / RATE) * 0.6 * 32767);
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return pcm;
    }

    private static byte[] concat(List<byte[]> frames) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        frames.forEach(out::writeBytes);
        return out.toByteArray();
    }

    private static double rms(byte[] pcm) {
        double sum = 0;
        int n = pcm.length / 2;
        for (int i = 0; i < n; i++) {
            int v = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            sum += (double) v * v;
        }
        return Math.sqrt(sum / n) / 32768;
    }

    private static int zeroCrossings(byte[] pcm) {
        int n = pcm.length / 2;
        int crossings = 0;
        int prev = 0;
        for (int i = 0; i < n; i++) {
            int v = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            if (prev != 0 && (v > 0) != (prev > 0)) {
                crossings++;
            }
            if (v != 0) {
                prev = v;
            }
        }
        return crossings;
    }
}
