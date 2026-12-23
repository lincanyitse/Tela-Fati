package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.config.ProviderSpec;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.EdgeTtsEngine;
import io.github.lincanyitse.telafati.local.OllamaLlmEngine;
import io.github.lincanyitse.telafati.local.OpenAiLlmEngine;
import io.github.lincanyitse.telafati.local.ProviderEngineFactory;
import io.github.lincanyitse.telafati.local.SherpaAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaStreamingAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaTtsEngine;
import io.github.lincanyitse.telafati.local.SherpaVadEngine;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.AdaptiveVadEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 演示 Runner 共用的引擎选型与目录约定工厂（统一处理 OpenAI 默认值、VAD 回退、providers 注册表选型与 ASR/TTS 选择逻辑）。 */
final class DemoEngines {

    private static final Logger LOGGER = LoggerFactory.getLogger(DemoEngines.class);

    private DemoEngines() {}

    static StreamingLlmEngine createLlm(
            String provider,
            String ollamaBaseUrl,
            String ollamaModel,
            String llmBaseUrl,
            String llmApiKey,
            String llmModel,
            Map<String, Map<String, Object>> providers) {
        String key = ProviderSpec.findKey(providers, provider);
        if (key != null) {
            LOGGER.info("LLM 使用 tela.fati.providers.{} 注册供应商", key);
            return ProviderEngineFactory.createLlm(new ProviderSpec(key, providers.get(key)));
        }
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

    /** ASR 选型：asrProvider 命中 tela.fati.providers 同名注册名时走云端 ASR，否则走本地模型目录约定。 */
    static AsrEngine createAsr(
            Path modelsRoot,
            String asrProvider,
            int sampleRate,
            Map<String, Map<String, Object>> providers) {
        String key = ProviderSpec.findKey(providers, asrProvider);
        if (key != null) {
            LOGGER.info("ASR 使用 tela.fati.providers.{} 注册供应商", key);
            return ProviderEngineFactory.createAsr(new ProviderSpec(key, providers.get(key)));
        }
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

    /** TTS 选型：ttsProvider 命中 tela.fati.providers 同名注册名时走注册供应商；否则 auto/edge/本地 vits 原逻辑。 */
    static StreamingTtsEngine createTts(
            Path modelsRoot, String ttsProvider, Map<String, Map<String, Object>> providers) {
        String key = ProviderSpec.findKey(providers, ttsProvider);
        if (key != null) {
            LOGGER.info("TTS 使用 tela.fati.providers.{} 注册供应商", key);
            return ProviderEngineFactory.createTts(new ProviderSpec(key, providers.get(key)));
        }
        Path ttsDir = modelsRoot.resolve("vits-melo-tts-zh_en");
        boolean hasLocal = Files.isDirectory(ttsDir);
        boolean useEdge =
                "edge".equalsIgnoreCase(ttsProvider)
                        || ("auto".equalsIgnoreCase(ttsProvider) && !hasLocal);
        if (useEdge) {
            LOGGER.info("TTS 使用云端 Edge TTS（MP3 经自研解码转 PCM）");
            return new EdgeTtsEngine("zh-CN-XiaoxiaoNeural");
        }
        if (!hasLocal) {
            LOGGER.error(
                    "本地 TTS 模型目录不存在: {}（可用 --tela.fati.demo.tts.provider=edge 或在 tela.fati.providers 配置云端 TTS）",
                    ttsDir);
            return null;
        }
        LOGGER.info("TTS 使用本地 sherpa vits 目录: {}", ttsDir);
        return SherpaTtsEngine.fromDir(ttsDir);
    }
}
