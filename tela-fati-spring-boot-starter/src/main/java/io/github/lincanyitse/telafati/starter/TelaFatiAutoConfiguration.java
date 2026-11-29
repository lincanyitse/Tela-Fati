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
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Tela Fati 自动装配：默认装配 local 模块的 Ollama LLM 与 sherpa-onnx TTS，
 * 并编排为 {@link TelaFatiPipeline}。实现类在 classpath 缺失（未引入 local）时自动跳过。
 */
@AutoConfiguration
@ConditionalOnClass(TelaFatiPipeline.class)
@EnableConfigurationProperties(TelaFatiProperties.class)
public class TelaFatiAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(OllamaLlmEngine.class)
    @ConditionalOnExpression("'ollama'.equals('${tela.fati.llm.provider:ollama}')")
    public StreamingLlmEngine telaFatiLlmEngine(TelaFatiProperties properties) {
        return new OllamaLlmEngine(properties.getOllama().getBaseUrl(), properties.getOllama().getModel());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(OpenAiLlmEngine.class)
    @ConditionalOnExpression("'openai'.equals('${tela.fati.llm.provider:}')")
    public StreamingLlmEngine telaFatiOpenAiLlmEngine(TelaFatiProperties properties) {
        TelaFatiProperties.Llm llm = properties.getLlm();
        String baseUrl = llm.getBaseUrl().isEmpty() ? "https://api.openai.com" : llm.getBaseUrl();
        String model = llm.getModel().isEmpty() ? "gpt-4o-mini" : llm.getModel();
        return new OpenAiLlmEngine(baseUrl, llm.getApiKey(), model);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(SherpaTtsEngine.class)
    @ConditionalOnExpression(
            "'${tela.fati.tts.provider:local}'.equals('local')"
                    + " && !'${tela.fati.tts.model-path:}'.isEmpty()")
    public StreamingTtsEngine telaFatiTtsEngine(TelaFatiProperties properties) {
        return new SherpaTtsEngine(
                properties.getTts().getModelPath(),
                properties.getTts().getTokensPath(),
                properties.getTts().getLexiconPath());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(SherpaVadEngine.class)
    @ConditionalOnExpression("!''.equals('${tela.fati.vad.model-path:}')")
    public StreamingVadEngine telaFatiVadEngine(TelaFatiProperties properties) {
        return new SherpaVadEngine(properties.getVad().getModelPath(), 16000);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(SherpaStreamingAsrEngine.class)
    @ConditionalOnExpression(
            "'streaming'.equals('${tela.fati.asr.provider:streaming}')"
                    + " && !''.equals('${tela.fati.asr.model-dir:}')")
    public AsrEngine telaFatiStreamingAsrEngine(TelaFatiProperties properties) {
        return new SherpaStreamingAsrEngine(properties.getAsr().getModelDir(), 16000);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(SherpaAsrEngine.class)
    @ConditionalOnExpression(
            "'offline'.equals('${tela.fati.asr.provider:}')"
                    + " && !''.equals('${tela.fati.asr.model-dir:}')")
    public AsrEngine telaFatiOfflineAsrEngine(TelaFatiProperties properties) {
        java.nio.file.Path dir = java.nio.file.Path.of(properties.getAsr().getModelDir());
        return new SherpaAsrEngine(
                io.github.lincanyitse.telafati.local.ModelFiles.requireModel(dir, "model"),
                io.github.lincanyitse.telafati.local.ModelFiles.requireText(dir, "tokens.txt"),
                16000);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnExpression("'edge'.equals('${tela.fati.tts.provider:}')")
    public StreamingTtsEngine telaFatiEdgeTtsEngine(TelaFatiProperties properties) {
        return new EdgeTtsEngine(properties.getTts().getVoice());
    }

    @Bean
    @ConditionalOnMissingBean
    public EngineSessionGuard telaFatiEngineSessionGuard() {
        return new EngineSessionGuard();
    }

    @Bean
    @ConditionalOnMissingBean
    public EmotionResolver telaFatiEmotionResolver() {
        return EmotionResolver.keywordHeuristic();
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({StreamingVadEngine.class, AsrEngine.class,
            StreamingLlmEngine.class, StreamingTtsEngine.class})
    public VoicePipeline telaFatiVoicePipeline(StreamingVadEngine vad, AsrEngine asr,
                                               StreamingLlmEngine llm, StreamingTtsEngine tts) {
        return new VoicePipeline(vad, asr, llm, tts);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({StreamingLlmEngine.class, StreamingTtsEngine.class})
    public TelaFatiPipeline telaFatiPipeline(StreamingLlmEngine llm, StreamingTtsEngine tts) {
        return new TelaFatiPipeline(llm, tts);
    }
}
