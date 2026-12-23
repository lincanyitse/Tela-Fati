package io.github.lincanyitse.telafati.codec;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.codec.nativeapi.NativeAudio;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class OpusCodecTest {

    @BeforeAll
    static void checkNative() {
        assertTrue(
                NativeAudio.isAvailable(),
                "tela_audio native 不可用: "
                        + (NativeAudio.lastFailure() != null
                                ? NativeAudio.lastFailure().getMessage()
                                : "unknown"));
    }

    static byte[] sine(double hz, double seconds, int rate) {
        int n = (int) (rate * seconds);
        short[] s = new short[n];
        for (int i = 0; i < n; i++)
            s[i] = (short) (Math.sin(2 * Math.PI * hz * i / rate) * 0.6 * 32767);
        return Pcm16.fromShorts(s);
    }

    static double rms(byte[] pcm) {
        short[] s = Pcm16.toShorts(pcm);
        if (s.length == 0) return 0;
        double sum = 0;
        for (short v : s) sum += (double) v * v;
        return Math.sqrt(sum / s.length) / 32768.0;
    }

    static int crossings(byte[] pcm) {
        short[] s = Pcm16.toShorts(pcm);
        int z = 0, prev = 0;
        for (short v : s) {
            if (v != 0) {
                if (prev != 0 && ((v > 0) != (prev > 0))) z++;
                prev = v;
            }
        }
        return z;
    }

    @Test
    void opusRoundTrip48k20msAndXiaozhi60ms() {
        byte[] pcm = sine(440, 1.0, 48000);
        try (OpusEncoder enc = new OpusEncoder(48000, 1, 32000, 20);
                OpusDecoder dec = new OpusDecoder(48000, 1)) {
            assertEquals(1920, enc.frameBytes());
            assertTrue(
                    enc.lookahead48k() > 0 && enc.lookahead48k() < 4800,
                    "lookahead: " + enc.lookahead48k());

            List<byte[]> packets = new ArrayList<>();
            for (int off = 0; off < pcm.length; off += enc.frameBytes()) {
                packets.add(enc.encodeFrame(Arrays.copyOfRange(pcm, off, off + enc.frameBytes())));
            }
            assertEquals(50, packets.size());
            assertTrue(packets.stream().allMatch(p -> p.length > 0));

            ByteArrayOutputStream decoded = new ByteArrayOutputStream();
            for (byte[] p : packets) decoded.writeBytes(dec.decodePacket(p));
            byte[] out = decoded.toByteArray();
            assertTrue(rms(out) > 0.25, "rms=" + rms(out));
            int zc = crossings(out);
            assertTrue(zc > 820 && zc < 940, "zeroCrossings=" + zc);

            byte[] plc = dec.decodePlc(20);
            assertEquals(48000 * 20 / 1000 * 2, plc.length);
        }

        // xiaozhi 24kHz 60ms: frameBytes 应为 2880
        try (OpusEncoder enc = new OpusEncoder(24000, 1, 24000, 60);
                OpusDecoder dec = new OpusDecoder(24000, 1)) {
            assertEquals(2880, enc.frameBytes());
            byte[] oneSec = sine(300, 1.0, 24000);
            List<byte[]> packets =
                    FlowCollectors.collectList(enc.encode(FlowPublishers.of(oneSec)));
            assertEquals(17, packets.size(), "16 整帧 + 1 补零帧");
            assertEquals(
                    2880, OpusPacketInfo.samplesPerPacket48k(packets.get(0)), "60ms @48k = 2880");
        }
    }

    @Test
    void opus2Point5msAndBuilderConfigWork() {
        try (OpusEncoder enc =
                        OpusEncoder.builder(48000, 1)
                                .application(OpusApplication.AUDIO)
                                .bitrate(64000)
                                .complexity(5)
                                .frameDurationMs(2.5)
                                .build();
                OpusDecoder dec = new OpusDecoder(48000, 1)) {
            assertEquals(120, enc.frameSamples());
            byte[] pcm = new byte[enc.frameBytes()];
            byte[] pkt = enc.encodeFrame(pcm);
            assertTrue(pkt.length > 0);
            assertEquals(120, OpusPacketInfo.samplesPerPacket48k(pkt), "2.5ms @48k = 120 samples");
            assertEquals(120 * 2, dec.decodePacket(pkt).length);
        }
    }

    @Test
    void oggWriterReaderRoundTripPreservesAudioDurationAndFrequency() throws Exception {
        byte[] pcm48 = sine(440, 1.0, 48000);
        ByteArrayOutputStream oggOut = new ByteArrayOutputStream();
        try (OpusEncoder enc = new OpusEncoder(48000, 1, 32000, 20)) {
            List<byte[]> packets = FlowCollectors.collectList(enc.encode(FlowPublishers.of(pcm48)));
            OggOpusWriter writer = new OggOpusWriter(oggOut, 1, enc.lookahead48k());
            for (byte[] p : packets) writer.writePacket(p);
            writer.close();
        }
        byte[] ogg = oggOut.toByteArray();
        assertEquals('O', ogg[0]);
        assertEquals('g', ogg[1]);
        assertEquals("OpusHead", new String(ogg, 28, 8, StandardCharsets.US_ASCII));

        OggOpusReader.OggOpusData parsed = OggOpusReader.read(ogg);
        assertEquals(1, parsed.channels());
        assertEquals(50, parsed.packets().size());

        PcmAudio decoded = OggOpusReader.decodeToPcm(ogg, 48000);
        assertEquals(48000, decoded.sampleRate());
        assertEquals(1, decoded.channels());
        // 50 * 20ms = 1.000s（±10ms 容差）
        int samples = decoded.pcm().length / 2;
        assertTrue(Math.abs(samples - 48000) < 480, "decoded samples=" + samples);
        assertTrue(rms(decoded.pcm()) > 0.25);
        int zc = crossings(decoded.pcm());
        assertTrue(zc > 830 && zc < 930, "decoded freq crossing count=" + zc);

        PcmAudio at16k = OggOpusReader.decodeToPcm(ogg, 16000);
        assertEquals(16000, at16k.sampleRate());
        assertTrue(
                Math.abs(at16k.pcm().length / 2 - 16000) < 200,
                "16k samples=" + (at16k.pcm().length / 2));
    }

    @Test
    void closeIsIdempotentAndUseAfterCloseThrows() {
        OpusEncoder enc = new OpusEncoder(24000, 1, 24000);
        enc.close();
        enc.close();
        assertFalse(enc.isRunning());
        assertThrows(
                IllegalStateException.class, () -> enc.encodeFrame(new byte[enc.frameBytes()]));
    }
}
