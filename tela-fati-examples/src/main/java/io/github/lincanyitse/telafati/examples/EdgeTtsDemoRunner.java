package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.local.EdgeTtsEngine;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Edge TTS Demo：文本 → 云端合成 → MP3 文件。
 *
 * <p>启动参数：{@code --tela.fati.demo.edge-tts=true}
 * 可选：{@code --tela.fati.demo.edge.text=...}、{@code --tela.fati.demo.edge.voice=...}、
 * {@code --tela.fati.demo.edge.output=<MP3 路径>}</p>
 */
@Component
@ConditionalOnProperty("tela.fati.demo.edge-tts")
public class EdgeTtsDemoRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(EdgeTtsDemoRunner.class);

    @Value("${tela.fati.demo.edge.text:你好，我是 Tela Fati。我是一个语音工具集，支持 VAD、ASR、LLM 和 TTS。}")
    private String text;

    @Value("${tela.fati.demo.edge.voice:zh-CN-XiaoxiaoNeural}")
    private String voice;

    @Value("${tela.fati.demo.edge.output:edge-output.mp3}")
    private String output;

    @Override
    public void run(String... args) throws IOException {
        log.info("Edge TTS 合成：voice={}，text={}", voice, text);
        long t0 = System.currentTimeMillis();
        try (StreamingTtsEngine tts = new EdgeTtsEngine(voice)) {
            List<byte[]> chunks = FlowCollectors.collectList(tts.synthesizeStream(text, Map.of()));
            Path outPath = Path.of(output);
            try (var out = Files.newOutputStream(outPath)) {
                for (byte[] chunk : chunks) {
                    out.write(chunk);
                }
            }
            long bytes = chunks.stream().mapToLong(c -> c.length).sum();
            log.info("完成：{}（{} 字节，{} ms）",
                    outPath.toAbsolutePath(), bytes, System.currentTimeMillis() - t0);
        } catch (Exception e) {
            log.error("Edge TTS 合成失败（需可访问 speech.platform.bing.com）", e);
        }
    }
}
