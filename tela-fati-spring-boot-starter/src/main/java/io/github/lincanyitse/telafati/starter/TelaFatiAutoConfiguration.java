package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.EdgeTtsEngine;
import io.github.lincanyitse.telafati.local.OllamaLlmEngine;
import io.github.lincanyitse.telafati.local.OpenAiLlmEngine;
import io.github.lincanyitse.telafati.local.SherpaAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaStreamingAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaTtsEngine;
import io.github.lincanyitse.telafati.local.SherpaVadEngine;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.AdaptiveVadEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.nio.file.Path;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Tela Fati 自动装配：支持零模型开箱即用的内置 adaptive VAD；配置 model-path 时可选 sherpa silero。 未引入 {@code
 * tela-fati-local} 时本地引擎类自动跳过（用户自定义 Bean 以 {@code @ConditionalOnMissingBean} 接管）。
 */
@AutoConfiguration
@EnableConfigurationProperties(TelaFatiProperties.class)
public class TelaFatiAutoConfiguration {

    /** 装配 Ollama 本地 LLM（provider=ollama，默认）。 */
    @Bean
    @ConditionalOnMissingBean(StreamingLlmEngine.class)
    @ConditionalOnProperty(
            prefix = "tela.fati.llm",
            name = "provider",
            havingValue = "ollama",
            matchIfMissing = true)
    @ConditionalOnClass(name = "io.github.lincanyitse.telafati.local.OllamaLlmEngine")
    public StreamingLlmEngine telaFatiLlmEngine(TelaFatiProperties properties) {
        return new OllamaLlmEngine(
                properties.getOllama().getBaseUrl(), properties.getOllama().getModel());
    }

    /** 装配 OpenAI 兼容云端 LLM（provider=openai，base-url/model 留空用引擎默认）。 */
    @Bean
    @ConditionalOnMissingBean(StreamingLlmEngine.class)
    @ConditionalOnProperty(prefix = "tela.fati.llm", name = "provider", havingValue = "openai")
    @ConditionalOnClass(name = "io.github.lincanyitse.telafati.local.OpenAiLlmEngine")
    public StreamingLlmEngine telaFatiOpenAiLlmEngine(TelaFatiProperties properties) {
        TelaFatiProperties.Llm llm = properties.getLlm();
        String baseUrl =
                hasText(llm.getBaseUrl()) ? llm.getBaseUrl() : OpenAiLlmEngine.DEFAULT_BASE_URL;
        String model = hasText(llm.getModel()) ? llm.getModel() : OpenAiLlmEngine.DEFAULT_MODEL;
        return new OpenAiLlmEngine(baseUrl, llm.getApiKey(), model);
    }

    /** 装配云端 Edge TTS（provider=edge，MP3 输出）。 */
    @Bean
    @ConditionalOnMissingBean(StreamingTtsEngine.class)
    @ConditionalOnProperty(prefix = "tela.fati.tts", name = "provider", havingValue = "edge")
    @ConditionalOnClass(name = "io.github.lincanyitse.telafati.local.EdgeTtsEngine")
    public StreamingTtsEngine telaFatiEdgeTtsEngine(TelaFatiProperties properties) {
        TelaFatiProperties.Tts t = properties.getTts();
        return new EdgeTtsEngine(t.getVoice(), t.getRate(), t.getPitch(), t.getVolume());
    }

    /** 装配本地 sherpa-onnx vits TTS（配置 model-path 时启用）。 */
    @Bean
    @ConditionalOnMissingBean(StreamingTtsEngine.class)
    @ConditionalOnProperty(prefix = "tela.fati.tts", name = "model-path")
    @ConditionalOnClass(name = "io.github.lincanyitse.telafati.local.SherpaTtsEngine")
    public StreamingTtsEngine telaFatiLocalTtsEngine(TelaFatiProperties properties) {
        TelaFatiProperties.Tts t = properties.getTts();
        return new SherpaTtsEngine(t.getModelPath(), t.getTokensPath(), t.getLexiconPath());
    }

    /** 装配 VAD：配置 model-path 且 provider 非 adaptive 时装 sherpa silero，否则用内置零模型 AdaptiveVadEngine。 */
    @Bean
    @ConditionalOnMissingBean(StreamingVadEngine.class)
    public StreamingVadEngine telaFatiVadEngine(TelaFatiProperties properties) {
        TelaFatiProperties.Vad v = properties.getVad();
        if (hasText(v.getModelPath()) && !"adaptive".equalsIgnoreCase(v.getProvider())) {
            return new SherpaVadEngine(v.getModelPath(), v.getSampleRate());
        }
        return new AdaptiveVadEngine(v.getSampleRate());
    }

    /** 装配 sherpa ASR（配置 model-dir 时启用；provider=offline 用 SenseVoice，否则流式 zipformer）。 */
    @Bean
    @ConditionalOnMissingBean(AsrEngine.class)
    @ConditionalOnProperty(prefix = "tela.fati.asr", name = "model-dir")
    @ConditionalOnClass(name = "io.github.lincanyitse.telafati.local.SherpaStreamingAsrEngine")
    public AsrEngine telaFatiAsrEngine(TelaFatiProperties properties) {
        String dir = properties.getAsr().getModelDir();
        if ("offline".equalsIgnoreCase(properties.getAsr().getProvider())) {
            return SherpaAsrEngine.fromDir(Path.of(dir), 16000);
        }
        return new SherpaStreamingAsrEngine(dir, 16000);
    }

    /** 装配引擎会话守卫（realtime / xiaozhi 共享并发上限，见 tela.fati.max-sessions）。 */
    @Bean
    @ConditionalOnMissingBean
    public EngineSessionGuard telaFatiEngineSessionGuard(TelaFatiProperties properties) {
        return new EngineSessionGuard(properties.getMaxSessions());
    }

    /** 装配情感解析器（关键词启发式，可用自定义 Bean 覆盖）。 */
    @Bean
    @ConditionalOnMissingBean
    public EmotionResolver telaFatiEmotionResolver() {
        return EmotionResolver.keywordHeuristic();
    }

    /** 装配语音对话编排（VAD/ASR/LLM/TTS 四引擎齐备时）。 */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({
        StreamingVadEngine.class,
        AsrEngine.class,
        StreamingLlmEngine.class,
        StreamingTtsEngine.class
    })
    public VoicePipeline telaFatiVoicePipeline(
            StreamingVadEngine vad, AsrEngine asr, StreamingLlmEngine llm, StreamingTtsEngine tts) {
        return new VoicePipeline(vad, asr, llm, tts);
    }

    /** 装配边想边说流水线（LLM/TTS 齐备时）。 */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({StreamingLlmEngine.class, StreamingTtsEngine.class})
    public TelaFatiPipeline telaFatiPipeline(StreamingLlmEngine llm, StreamingTtsEngine tts) {
        return new TelaFatiPipeline(llm, tts);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
