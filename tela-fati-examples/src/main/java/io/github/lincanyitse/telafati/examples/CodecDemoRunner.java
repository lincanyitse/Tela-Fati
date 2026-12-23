package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.WavFile;
import io.github.lincanyitse.telafati.codec.AudioResampler;
import io.github.lincanyitse.telafati.codec.Mp3Decoder;
import io.github.lincanyitse.telafati.codec.Mp3Encoder;
import io.github.lincanyitse.telafati.codec.OggOpusReader;
import io.github.lincanyitse.telafati.codec.OggOpusWriter;
import io.github.lincanyitse.telafati.codec.OpusEncoder;
import io.github.lincanyitse.telafati.codec.PcmAudio;
import io.github.lincanyitse.telafati.codec.PcmPreprocessor;
import io.github.lincanyitse.telafati.codec.SpeexDecoder;
import io.github.lincanyitse.telafati.codec.SpeexEncoder;
import io.github.lincanyitse.telafati.codec.nativeapi.NativeAudio;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 自研音频编解码与处理全链路演示（无需任何 AI 模型、无需网络）： WAV / Opus+Ogg 封装解封装 / MP3 编码+流式解码 / Speex WB / libsoxr 重采样 /
 * SpeexDSP 降噪。
 *
 * <p>启动：{@code java -jar tela-fati-examples.jar --tela.fati.demo.codec=true
 * --tela.fati.demo.codec.output-dir=./out}
 */
@Component
@ConditionalOnProperty("tela.fati.demo.codec")
public class CodecDemoRunner implements CommandLineRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(CodecDemoRunner.class);

    @Value("${tela.fati.demo.codec.output-dir:codec-demo-output}")
    private String outputDir;

    @Override
    public void run(String... args) throws Exception {
        Path dir = Path.of(outputDir).toAbsolutePath().normalize();
        Files.createDirectories(dir);
        LOGGER.info(
                "tela_audio native 已加载: version={} path={} platform={}",
                NativeAudio.libraryVersion(),
                NativeAudio.loadedPathDescription(),
                NativeAudio.platformId());

        int rate = 16000;
        byte[] pcm16k = syllabicSignal(rate, 2.0);
        byte[] wavFilePcm = pcm16k;
        WavFile.write(dir.resolve("01-source.wav"), wavFilePcm, rate, 1);
        LOGGER.info("[1/6] WAV 原始写入: {} ({} 字节)", dir.resolve("01-source.wav"), pcm16k.length);

        // Opus 48k + Ogg 封装 -> 解码回 16k
        byte[] pcm48k = AudioResampler.resample(pcm16k, 16000, 48000);
        List<byte[]> opusPackets;
        int lookahead48k;
        try (OpusEncoder enc = new OpusEncoder(48000, 1, 32000)) {
            lookahead48k = enc.lookahead48k();
            opusPackets =
                    FlowCollectors.collectList(
                            enc.encode(
                                    FlowPublishers.fromIterable(
                                            PcmFrames.split(pcm48k, enc.frameBytes()))));
        }
        ByteArrayOutputStream oggBuf = new ByteArrayOutputStream();
        OggOpusWriter.write(oggBuf, opusPackets, 1, lookahead48k);
        Path opusFile = dir.resolve("02-opus.opus");
        Files.write(opusFile, oggBuf.toByteArray());
        PcmAudio opusBack = OggOpusReader.decodeToPcm(oggBuf.toByteArray(), 16000);
        WavFile.write(dir.resolve("02-opus-roundtrip.wav"), opusBack.pcm(), 16000, 1);
        LOGGER.info(
                "[2/6] Opus 编码 + Ogg 封装 + 解封装解码: {} 包, {} 字节 (WAV {} 字节, 约 1/{})",
                opusPackets.size(),
                oggBuf.size(),
                pcm16k.length,
                Math.max(1, pcm16k.length / Math.max(1, oggBuf.size())));

        // MP3 编码 + minimp3 流式解码
        byte[] mp3Bytes = Mp3Encoder.encodeAll(pcm16k, rate, 1, 48000);
        Files.write(dir.resolve("03-mp3.mp3"), mp3Bytes);
        PcmAudio mp3Back;
        try (Mp3Decoder dec = new Mp3Decoder()) {
            // 模拟网络碎包按 100 字节切喂
            ByteArrayOutputStream acc = new ByteArrayOutputStream();
            for (int off = 0; off < mp3Bytes.length; off += 100) {
                acc.writeBytes(
                        dec.decode(
                                Arrays.copyOfRange(
                                        mp3Bytes, off, Math.min(mp3Bytes.length, off + 100))));
            }
            acc.writeBytes(dec.finish());
            mp3Back = new PcmAudio(acc.toByteArray(), dec.sampleRate(), dec.channels());
        }
        WavFile.write(
                dir.resolve("03-mp3-roundtrip.wav"),
                mp3Back.pcm(),
                mp3Back.sampleRate(),
                mp3Back.channels());
        LOGGER.info(
                "[3/6] MP3 (libmp3lame CBR 48kbps) 编码 + minimp3 解码: {} 字节 (WAV 的 1/{}), 解码采样率 {}Hz 声道 {}",
                mp3Bytes.length,
                pcm16k.length / Math.max(1, mp3Bytes.length),
                mp3Back.sampleRate(),
                mp3Back.channels());

        // Speex WB 16k + 1字节长度头 + SpeexDSP 降噪
        byte[] spxPcmConcat;
        try (SpeexEncoder spxEnc =
                        SpeexEncoder.builder(rate)
                                .quality(7)
                                .denoise(true)
                                .lengthHeader(true)
                                .build();
                SpeexDecoder spxDec = new SpeexDecoder(rate, false, true)) {
            byte[] hdr = spxEnc.headerPacket();
            ByteArrayOutputStream frames = new ByteArrayOutputStream();
            for (byte[] frame : PcmFrames.split(pcm16k, spxEnc.frameBytes())) {
                frames.writeBytes(spxEnc.encodeFrame(frame));
            }
            byte[] packed = frames.toByteArray();
            // 按 1 字节长度切回每个 Speex 包并解码
            ByteArrayOutputStream decAcc = new ByteArrayOutputStream();
            int pos = 0;
            while (pos < packed.length) {
                int len = packed[pos] & 0xFF;
                if (pos + 1 + len > packed.length) break;
                byte[] pkt = Arrays.copyOfRange(packed, pos, pos + 1 + len);
                decAcc.writeBytes(spxDec.decodePacket(pkt));
                pos += 1 + len;
            }
            byte[] spxRawFile = new byte[hdr.length + packed.length];
            System.arraycopy(hdr, 0, spxRawFile, 0, hdr.length);
            System.arraycopy(packed, 0, spxRawFile, hdr.length, packed.length);
            Files.write(dir.resolve("04-speex-wb.spxraw"), spxRawFile);
            spxPcmConcat = decAcc.toByteArray();
            WavFile.write(dir.resolve("04-speex-roundtrip.wav"), spxPcmConcat, rate, 1);
            LOGGER.info(
                    "[4/6] Speex WB (16k, 开启降噪与长度头): 编码载荷 {} 字节（WAV 的 1/{}），SpeexHeader {} 字节",
                    packed.length,
                    pcm16k.length / Math.max(1, packed.length),
                    hdr.length);
        }

        // libsoxr 16k -> 24k 重采样
        byte[] pcm24k = AudioResampler.resample(pcm16k, 16000, 24000);
        WavFile.write(dir.resolve("05-resampled-24k.wav"), pcm24k, 24000, 1);
        LOGGER.info(
                "[5/6] libsoxr 重采样 16k -> 24k: {} 样本 -> {} 样本 (期望 1.5x)",
                pcm16k.length / 2,
                pcm24k.length / 2);

        // SpeexDSP 独立预处理器降噪（带白噪声）
        byte[] noisy = addNoise(pcm16k, 0.12, 12345L);
        byte[] denoised;
        try (PcmPreprocessor pp = PcmPreprocessor.builder(rate).denoise(true).agc(false).build()) {
            denoised = pp.process(noisy);
        }
        WavFile.write(dir.resolve("06-denoised.wav"), denoised, rate, 1);
        double noiseRms = rms(noisy), denoisedRms = rms(denoised);
        LOGGER.info(
                "[6/6] SpeexDSP 降噪: RMS {} -> {} ({})",
                String.format("%.4f", noiseRms),
                String.format("%.4f", denoisedRms),
                denoisedRms < noiseRms ? "噪声能量下降" : "完成");

        LOGGER.info("Codec Demo 全部完成，输出目录: {}", dir);
    }

    private static byte[] syllabicSignal(int rate, double seconds) {
        int n = (int) (rate * seconds);
        short[] s = new short[n];
        for (int i = 0; i < n; i++) {
            double t = (double) i / rate;
            double envelope = (t % 0.4 < 0.25) ? 1.0 : 0.05; // 模拟说话的音节包络与间隙
            double v =
                    (Math.sin(2 * Math.PI * 220 * t) * 0.5 + Math.sin(2 * Math.PI * 550 * t) * 0.3)
                            * envelope;
            s[i] = (short) (v * 0.6 * 32767);
        }
        return Pcm16.fromShorts(s);
    }

    private static byte[] addNoise(byte[] pcm, double level, long seed) {
        short[] s = Pcm16.toShorts(pcm);
        Random rnd = new Random(seed);
        for (int i = 0; i < s.length; i++) {
            int v = s[i] + (int) (rnd.nextGaussian() * level * 32767);
            s[i] = (short) Math.max(-32768, Math.min(32767, v));
        }
        return Pcm16.fromShorts(s);
    }

    private static double rms(byte[] pcm) {
        short[] s = Pcm16.toShorts(pcm);
        double sum = 0;
        for (short v : s) sum += (double) v * v;
        return Math.sqrt(sum / Math.max(1, s.length)) / 32768.0;
    }
}
