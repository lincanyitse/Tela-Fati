package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.config.ProviderSpec;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.EdgeTtsEngine;
import io.github.lincanyitse.telafati.local.OllamaLlmEngine;
import io.github.lincanyitse.telafati.local.OpenAiLlmEngine;
import io.github.lincanyitse.telafati.local.ProviderEngineFactory;
import io.github.lincanyitse.telafati.local.PunctuatingAsrEngine;
import io.github.lincanyitse.telafati.local.PunctuationRestorer;
import io.github.lincanyitse.telafati.local.SherpaAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaPunctuationRestorer;
import io.github.lincanyitse.telafati.local.SherpaStreamingAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaTtsEngine;
import io.github.lincanyitse.telafati.local.SherpaVadEngine;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.AdaptiveVadEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

/**
 * Tela Fati 自动装配：支持零模型开箱即用的内置 adaptive VAD；配置 model-path 时可选 sherpa silero。 LLM / ASR / TTS
 * 同时支持传统强类型配置（向后兼容） 与 {@code tela.fati.providers.<name>} Map 注册表（在 {@code llm/asr/tts.provider}
 * 填注册名）。未引入 {@code tela-fati-local} 时云端/本地引擎 Bean 自动跳过（用户自定义 Bean 以
 * {@code @ConditionalOnMissingBean} 接管）。 local 模块的类只出现在方法体内部（含私有方法在内的所有方法签名均不含 local 类型），配合类/方法上的
 * {@code @ConditionalOnClass(name=...)} 保证 local 缺席时不触发链接错误。
 */
@AutoConfiguration
@EnableConfigurationProperties(TelaFatiProperties.class)
public class TelaFatiAutoConfiguration {

    /**
     * 装配流式 LLM：优先按 llm.provider 命中 providers 注册表；否则回退旧 provider（ollama 默认 / openai 兼容）， 未知 provider
     * 抛带中文指引的异常（不返回 null Bean）。
     */
    @Bean
    @ConditionalOnMissingBean(StreamingLlmEngine.class)
    @ConditionalOnClass(name = "io.github.lincanyitse.telafati.local.ProviderEngineFactory")
    public StreamingLlmEngine telaFatiLlmEngine(TelaFatiProperties properties) {
        String provider = properties.getLlm().getProvider();
        Map<String, Object> regEntry = ProviderSpec.findEntry(properties.getProviders(), provider);
        if (regEntry != null) {
            return ProviderEngineFactory.createLlm(new ProviderSpec(provider, regEntry));
        }
        if ("openai".equalsIgnoreCase(provider)) {
            TelaFatiProperties.Llm llm = properties.getLlm();
            String baseUrl =
                    hasText(llm.getBaseUrl()) ? llm.getBaseUrl() : OpenAiLlmEngine.DEFAULT_BASE_URL;
            String model = hasText(llm.getModel()) ? llm.getModel() : OpenAiLlmEngine.DEFAULT_MODEL;
            return new OpenAiLlmEngine(baseUrl, llm.getApiKey(), model);
        }
        if (provider == null || "ollama".equalsIgnoreCase(provider)) {
            return new OllamaLlmEngine(
                    properties.getOllama().getBaseUrl(), properties.getOllama().getModel());
        }
        throw new IllegalArgumentException(
                "未识别的 tela.fati.llm.provider='"
                        + provider
                        + "'；可设为 ollama/openai，或在 tela.fati.providers 下定义同名条目（填写其 type）");
    }

    /**
     * 装配 TTS：优先按 tts.provider 命中 providers 注册表；否则 edge 云端 Edge TTS 或 model-path 非空的本地 sherpa vits。
     */
    @Bean
    @ConditionalOnMissingBean(StreamingTtsEngine.class)
    @ConditionalOnClass(name = "io.github.lincanyitse.telafati.local.ProviderEngineFactory")
    @Conditional(ProviderBeanConditions.TtsCondition.class)
    public StreamingTtsEngine telaFatiTtsEngine(TelaFatiProperties properties) {
        TelaFatiProperties.Tts t = properties.getTts();
        String provider = t.getProvider();
        Map<String, Object> regEntry = ProviderSpec.findEntry(properties.getProviders(), provider);
        if (regEntry != null) {
            return ProviderEngineFactory.createTts(new ProviderSpec(provider, regEntry));
        }
        if ("edge".equalsIgnoreCase(provider)) {
            return new EdgeTtsEngine(t.getVoice(), t.getRate(), t.getPitch(), t.getVolume());
        }
        if (hasText(t.getModelPath())) {
            return new SherpaTtsEngine(t.getModelPath(), t.getTokensPath(), t.getLexiconPath());
        }
        throw new IllegalArgumentException(
                "未识别的 tela.fati.tts.provider='"
                        + provider
                        + "'；可设为 edge、配置 tts.model-path，或在 tela.fati.providers 下定义同名条目");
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

    /**
     * 装配 ASR：优先按 asr.provider 命中 providers 注册表（云端 ASR，无需 model-dir）；否则按 model-dir 装本地 sherpa
     * （offline=SenseVoice，否则流式 zipformer）。开启 tela.fati.punctuation.enabled 时额外包装标点恢复装饰器。
     */
    @Bean
    @ConditionalOnMissingBean(AsrEngine.class)
    @ConditionalOnClass(name = "io.github.lincanyitse.telafati.local.ProviderEngineFactory")
    @Conditional(ProviderBeanConditions.AsrCondition.class)
    public AsrEngine telaFatiAsrEngine(
            TelaFatiProperties properties, ConfigurableListableBeanFactory beanFactory) {
        AsrEngine engine = createBaseAsr(properties);
        TelaFatiProperties.Punctuation p = properties.getPunctuation();
        if (p != null && p.isEnabled() && !(engine instanceof PunctuatingAsrEngine)) {
            PunctuationRestorer restorer =
                    beanFactory.getBeanProvider(PunctuationRestorer.class).getIfUnique();
            if (restorer == null) {
                String modelPath = p.getModelPath();
                if (!hasText(modelPath)) {
                    throw new IllegalArgumentException(
                            "tela.fati.punctuation.enabled=true 时需配置 tela.fati.punctuation.model-path（CT-Transformer model.onnx），或在容器中提供唯一的 PunctuationRestorer Bean");
                }
                restorer = new SherpaPunctuationRestorer(modelPath);
            }
            return new PunctuatingAsrEngine(engine, restorer);
        }
        return engine;
    }

    private static AsrEngine createBaseAsr(TelaFatiProperties properties) {
        String provider = properties.getAsr().getProvider();
        Map<String, Object> regEntry = ProviderSpec.findEntry(properties.getProviders(), provider);
        if (regEntry != null) {
            return ProviderEngineFactory.createAsr(new ProviderSpec(provider, regEntry));
        }
        String dir = properties.getAsr().getModelDir();
        if (hasText(dir)) {
            if ("offline".equalsIgnoreCase(provider)) {
                return SherpaAsrEngine.fromDir(Path.of(dir), 16000);
            }
            return new SherpaStreamingAsrEngine(dir, 16000);
        }
        throw new IllegalArgumentException(
                "未识别的 tela.fati.asr.provider='"
                        + provider
                        + "' 且未配置 asr.model-dir；可配置 model-dir 或在 tela.fati.providers 下定义同名云端 ASR 条目");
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
