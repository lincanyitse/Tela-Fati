package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.EdgeTtsEngine;
import io.github.lincanyitse.telafati.local.OllamaLlmEngine;
import io.github.lincanyitse.telafati.local.SherpaTtsEngine;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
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
    public StreamingLlmEngine telaFatiLlmEngine(TelaFatiProperties properties) {
        return new OllamaLlmEngine(properties.getOllama().getBaseUrl(), properties.getOllama().getModel());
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
    @ConditionalOnClass(EdgeTtsEngine.class)
    @ConditionalOnExpression("'edge'.equals('${tela.fati.tts.provider:}')")
    public StreamingTtsEngine telaFatiEdgeTtsEngine(TelaFatiProperties properties) {
        return new EdgeTtsEngine(properties.getTts().getVoice());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({StreamingLlmEngine.class, StreamingTtsEngine.class})
    public TelaFatiPipeline telaFatiPipeline(StreamingLlmEngine llm, StreamingTtsEngine tts) {
        return new TelaFatiPipeline(llm, tts);
    }
}
