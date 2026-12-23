package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.audio.WavFile;
import io.github.lincanyitse.telafati.codec.Mp3Encoder;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.PcmTtsEngine;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.starter.TelaFatiPipeline;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 边想边说 Pipeline Demo：LLM 流式 -> 分句 -> TTS（本地 sherpa vits、Edge TTS 或 providers 注册云端/WS TTS）-> WAV /
 * OPUS / MP3 文件。
 */
@Component
@ConditionalOnProperty("tela.fati.demo.pipeline")
public class PipelineDemoRunner implements CommandLineRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(PipelineDemoRunner.class);

    private final TelaFatiProperties telaProperties;

    /** 构造器注入全局配置（读取 providers 注册表）。 */
    public PipelineDemoRunner(TelaFatiProperties telaProperties) {
        this.telaProperties = telaProperties;
    }

    @Value("${tela.fati.demo.models:}")
    private String modelsDir;

    @Value("${tela.fati.demo.ollama.base-url:http://localhost:11434}")
    private String ollamaBaseUrl;

    @Value("${tela.fati.demo.ollama.model:qwen2.5:7b}")
    private String ollamaModel;

    @Value("${tela.fati.demo.llm.provider:ollama}")
    private String llmProvider;

    @Value("${tela.fati.demo.llm.base-url:}")
    private String llmBaseUrl;

    @Value("${tela.fati.demo.llm.api-key:}")
    private String llmApiKey;

    @Value("${tela.fati.demo.llm.model:}")
    private String llmModel;

    @Value("${tela.fati.demo.tts.provider:auto}")
    private String ttsProvider;

    @Value("${tela.fati.demo.prompt:你好，我是 Tela Fati。我们的 Opus 和 MP3 编解码都是自己用 JNA 加 C 封装实现的。}")
    private String prompt;

    @Value("${tela.fati.demo.output:pipeline-output.wav}")
    private String output;

    @Override
    public void run(String... args) throws Exception {
        Path root = modelsDir.isEmpty() ? Path.of("") : Path.of(modelsDir);
        StreamingTtsEngine rawTts =
                DemoEngines.createTts(root, ttsProvider, telaProperties.getProviders());
        if (rawTts == null) return;

        StreamingLlmEngine llm =
                DemoEngines.createLlm(
                        llmProvider,
                        ollamaBaseUrl,
                        ollamaModel,
                        llmBaseUrl,
                        llmApiKey,
                        llmModel,
                        telaProperties.getProviders());

        int pcmRate =
                "pcm16".equalsIgnoreCase(rawTts.outputEncoding())
                        ? rawTts.outputSampleRate()
                        : 24000;
        try (llm;
                StreamingTtsEngine pcmTts = new PcmTtsEngine(rawTts, pcmRate)) {
            TelaFatiPipeline pipeline = new TelaFatiPipeline(llm, pcmTts);
            long t0 = System.currentTimeMillis();
            List<byte[]> chunks = FlowCollectors.collectList(pipeline.speak(prompt));
            ByteArrayOutputStream pcm = new ByteArrayOutputStream();
            chunks.forEach(pcm::writeBytes);
            long elapsed = System.currentTimeMillis() - t0;

            Path outPath = Path.of(output).toAbsolutePath();
            if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
            String name = outPath.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.endsWith(".opus")) {
                DemoOutputs.writeMonoOggOpus(outPath, pcm.toByteArray(), pcmRate);
            } else if (name.endsWith(".mp3")) {
                byte[] mp3 = Mp3Encoder.encodeAll(pcm.toByteArray(), pcmRate, 1, 64000);
                Files.write(outPath, mp3);
            } else {
                WavFile.write(outPath, pcm.toByteArray(), pcmRate, 1);
            }
            LOGGER.info("Pipeline 完成: {} (PCM {} 字节, 端到端 {} ms)", outPath, pcm.size(), elapsed);
        }
    }
}
