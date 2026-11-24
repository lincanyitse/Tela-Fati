package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.examples.support.WavWriter;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.OllamaLlmEngine;
import io.github.lincanyitse.telafati.local.SherpaTtsEngine;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.starter.TelaFatiPipeline;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.net.ConnectException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 边想边说 Pipeline Demo：LLM 流式输出 → 分句 → 逐句 TTS 合成 → WAV 文件。
 *
 * <p>启动参数：{@code --tela.fati.demo.pipeline=true --tela.fati.demo.models=<模型目录>}
 * 可选：{@code --tela.fati.demo.ollama.base-url=...}、{@code --tela.fati.demo.ollama.model=...}、
 * {@code --tela.fati.demo.prompt=...}、{@code --tela.fati.demo.output=<WAV 路径>}</p>
 */
@Component
@ConditionalOnProperty("tela.fati.demo.pipeline")
public class PipelineDemoRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(PipelineDemoRunner.class);

    @Value("${tela.fati.demo.models:}")
    private String modelsDir;

    @Value("${tela.fati.demo.ollama.base-url:http://localhost:11434}")
    private String baseUrl;

    @Value("${tela.fati.demo.ollama.model:qwen2.5:7b}")
    private String model;

    @Value("${tela.fati.demo.prompt:你好，我是 Tela Fati。我是一个语音工具集，支持 VAD、ASR、LLM 和 TTS。}")
    private String prompt;

    @Value("${tela.fati.demo.output:pipeline-output.wav}")
    private String output;

    @Override
    public void run(String... args) throws Exception {
        Path ttsDir = Path.of(modelsDir, "vits-melo-tts-zh_en");
        Path ttsModel = ttsDir.resolve("model.onnx");
        if (!Files.isRegularFile(ttsModel)) {
            ttsModel = ttsDir.resolve("model.int8.onnx");
        }
        Path tokens = ttsDir.resolve("tokens.txt");
        Path lexicon = ttsDir.resolve("lexicon.txt");
        if (!Files.isRegularFile(ttsModel) || !Files.isRegularFile(tokens)) {
            log.error("TTS 模型缺失: {}。请下载 vits-melo-tts-zh_en 模型包"
                    + "（见 https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/vits.html），"
                    + "解压到 <模型目录>/vits-melo-tts-zh_en/。", ttsDir);
            return;
        }

        try (StreamingLlmEngine llm = new OllamaLlmEngine(baseUrl, model);
             SherpaTtsEngine tts = new SherpaTtsEngine(
                     ttsModel.toString(), tokens.toString(),
                     Files.isRegularFile(lexicon) ? lexicon.toString() : "")) {
            TelaFatiPipeline pipeline = new TelaFatiPipeline(llm, tts);

            long t0 = System.currentTimeMillis();
            List<byte[]> chunks = FlowCollectors.collectList(pipeline.speak(prompt));
            ByteArrayOutputStream pcm = new ByteArrayOutputStream();
            chunks.forEach(pcm::writeBytes);
            long elapsed = System.currentTimeMillis() - t0;

            Path outPath = Path.of(output);
            WavWriter.write(outPath, pcm.toByteArray(), tts.sampleRate());
            double seconds = pcm.size() / 2.0 / tts.sampleRate();
            log.info("Pipeline 完成：{} 秒音频已写出到 {}（{} Hz，端到端 {} ms）",
                    String.format("%.2f", seconds), outPath.toAbsolutePath(), tts.sampleRate(), elapsed);
        } catch (Exception e) {
            if (e instanceof ConnectException) {
                log.error("无法连接 Ollama（{}）。请先启动 Ollama 服务。", baseUrl);
            } else {
                throw e;
            }
        }
    }
}
