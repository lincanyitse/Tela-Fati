package io.github.lincanyitse.telafati.starter.realtime;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.codec.ResampleBackend;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.starter.EngineSessionGuard;
import io.github.lincanyitse.telafati.starter.TelaFatiAutoConfiguration;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * OpenAI Realtime 兼容端点自动装配：{@code tela.fati.realtime.enabled=true} 且四引擎齐备时启用。 支持任意编码输出的 TTS（MP3 输出
 * TTS 经自研解码与重采样自动转 24kHz PCM）。
 */
@AutoConfiguration(after = TelaFatiAutoConfiguration.class)
@ConditionalOnClass(
        value = TextWebSocketHandler.class,
        name = "io.github.lincanyitse.telafati.local.PcmTtsEngine")
@ConditionalOnProperty(prefix = "tela.fati.realtime", name = "enabled", havingValue = "true")
@ConditionalOnBean({
    StreamingVadEngine.class,
    AsrEngine.class,
    StreamingLlmEngine.class,
    StreamingTtsEngine.class
})
@EnableConfigurationProperties(TelaFatiProperties.class)
@EnableWebSocket
public class RealtimeAutoConfiguration implements WebSocketConfigurer {

    private final RealtimeWebSocketHandler handler;

    /**
     * 创建装配器：按配置构建 {@link RealtimeWebSocketHandler} 并注册 {@code /v1/realtime} 端点。
     *
     * @param vad 流式 VAD 引擎
     * @param asr ASR 引擎
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     * @param properties 配置属性（codec.resample-backend、realtime.api-key）
     * @param guard 引擎会话守卫（并发上限）
     */
    public RealtimeAutoConfiguration(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            TelaFatiProperties properties,
            EngineSessionGuard guard) {
        ResampleBackend backend =
                ResampleBackend.fromString(properties.getCodec().getResampleBackend());
        String apiKey = properties.getRealtime().getApiKey();
        this.handler =
                new RealtimeWebSocketHandler(
                        vad, asr, llm, tts, apiKey, "tela-fati", guard, backend);
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/v1/realtime").setAllowedOrigins("*");
    }
}
