package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.WavFile;
import io.github.lincanyitse.telafati.codec.Mp3Decoder;
import io.github.lincanyitse.telafati.codec.PcmAudio;
import io.github.lincanyitse.telafati.local.EdgeTtsEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Edge TTS Demo（无需任何模型）：输出格式按扩展名自动选择 mp3 / wav / opus。 MP3 -> PCM 使用自研 C wrapper minimp3 解码，PCM ->
 * Opus 使用自研 C wrapper libopus + 纯 Java Ogg 封装。
 */
@Component
@ConditionalOnProperty("tela.fati.demo.edge-tts")
public class EdgeTtsDemoRunner implements CommandLineRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(EdgeTtsDemoRunner.class);

    @Value("${tela.fati.demo.edge.text:你好，我是 Tela Fati。这一次编解码器也是我们自己造的轮子。}")
    private String text;

    @Value("${tela.fati.demo.edge.voice:zh-CN-XiaoxiaoNeural}")
    private String voice;

    @Value("${tela.fati.demo.edge.output:edge-output.mp3}")
    private String output;

    @Override
    public void run(String... args) throws Exception {
        LOGGER.info("Edge TTS 合成: voice={}, text={}", voice, text);
        long t0 = System.currentTimeMillis();
        byte[] mp3;
        try (EdgeTtsEngine tts = new EdgeTtsEngine(voice)) {
            mp3 = tts.synthesize(text, Map.of());
        }
        Path outPath = Path.of(output).toAbsolutePath();
        if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
        writeAudio(outPath, mp3);
        LOGGER.info(
                "Edge TTS 完成（{} ms）: {} ({} 字节, MP3 原始 {} 字节)",
                System.currentTimeMillis() - t0,
                outPath,
                Files.size(outPath),
                mp3.length);
    }

    static void writeAudio(Path outPath, byte[] mp3Bytes) throws Exception {
        String name = outPath.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".wav")) {
            PcmAudio pcm = Mp3Decoder.decodeAll(mp3Bytes);
            WavFile.write(outPath, pcm.pcm(), pcm.sampleRate(), pcm.channels());
        } else if (name.endsWith(".opus")) {
            PcmAudio pcm = Mp3Decoder.decodeAll(mp3Bytes);
            byte[] mono =
                    pcm.channels() == 1
                            ? pcm.pcm()
                            : Pcm16.downmixToMono(pcm.pcm(), pcm.channels());
            DemoOutputs.writeMonoOggOpus(outPath, mono, pcm.sampleRate());
        } else {
            Files.write(outPath, mp3Bytes);
        }
    }
}
