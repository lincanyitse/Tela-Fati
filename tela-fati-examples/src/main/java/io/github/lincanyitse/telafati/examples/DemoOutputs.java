package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.codec.AudioResampler;
import io.github.lincanyitse.telafati.codec.OggOpusWriter;
import io.github.lincanyitse.telafati.codec.OpusEncoder;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 演示输出文件的共享写入助手。 */
final class DemoOutputs {

    private DemoOutputs() {}

    /** 将单声道 PCM16 重采样到 48kHz、编码为 Opus 并封装为 Ogg Opus（.opus）文件。 */
    static void writeMonoOggOpus(Path outPath, byte[] pcm, int sampleRate) throws IOException {
        byte[] pcm48 = AudioResampler.resample(pcm, sampleRate, 48000);
        try (OpusEncoder enc = new OpusEncoder(48000, 1, 32000)) {
            List<byte[]> packets =
                    FlowCollectors.collectList(
                            enc.encode(
                                    FlowPublishers.fromIterable(
                                            PcmFrames.split(pcm48, enc.frameBytes()))));
            try (var os = Files.newOutputStream(outPath)) {
                OggOpusWriter.write(os, packets, 1, enc.lookahead48k());
            }
        }
    }
}
