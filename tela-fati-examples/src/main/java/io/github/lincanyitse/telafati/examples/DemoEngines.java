package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.OllamaLlmEngine;
import io.github.lincanyitse.telafati.local.OpenAiLlmEngine;
import io.github.lincanyitse.telafati.local.SherpaAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaStreamingAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaVadEngine;
import io.github.lincanyitse.telafati.vad.AdaptiveVadEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 演示 Runner 共用的引擎选型与目录约定工厂（统一处理 OpenAI 默认值、VAD 回退与 ASR 选择逻辑）。 */
final class DemoEngines {

    private static final Logger LOGGER = LoggerFactory.getLogger(DemoEngines.class);

    private DemoEngines() {}

    static StreamingLlmEngine createLlm(
            String provider,
            String ollamaBaseUrl,
            String ollamaModel,
            String llmBaseUrl,
            String llmApiKey,
            String llmModel) {
        if ("openai".equalsIgnoreCase(provider)) {
            String url = llmBaseUrl.isEmpty() ? OpenAiLlmEngine.DEFAULT_BASE_URL : llmBaseUrl;
            String model = llmModel.isEmpty() ? OpenAiLlmEngine.DEFAULT_MODEL : llmModel;
            return new OpenAiLlmEngine(url, llmApiKey, model);
        }
        return new OllamaLlmEngine(ollamaBaseUrl, ollamaModel);
    }

    static StreamingVadEngine createVad(Path modelsRoot, String vadProvider, int sampleRate) {
        Path sileroFile = modelsRoot.resolve("silero_vad.onnx");
        boolean useSilero =
                !"adaptive".equalsIgnoreCase(vadProvider) && Files.isRegularFile(sileroFile);
        if (useSilero) {
            LOGGER.info("VAD 使用 sherpa silero: {}", sileroFile);
            return new SherpaVadEngine(sileroFile.toString(), sampleRate);
        }
        LOGGER.info("VAD 使用内置自研 AdaptiveVadEngine（无 silero 模型也可运行）");
        return new AdaptiveVadEngine(sampleRate);
    }

    static AsrEngine createAsr(Path modelsRoot, String asrProvider, int sampleRate) {
        Path senseDir = modelsRoot.resolve("sense-voice");
        Path zipDir = modelsRoot.resolve("streaming-zipformer-zh-14M");
        boolean hasSense = Files.isDirectory(senseDir);
        boolean useOffline =
                "offline".equalsIgnoreCase(asrProvider)
                        || ("auto".equalsIgnoreCase(asrProvider) && hasSense);
        if (useOffline) {
            if (!hasSense) {
                throw new IllegalArgumentException("缺少 SenseVoice 模型目录: " + senseDir);
            }
            return SherpaAsrEngine.fromDir(senseDir, sampleRate);
        }
        return new SherpaStreamingAsrEngine(zipDir.toString(), sampleRate);
    }
}
