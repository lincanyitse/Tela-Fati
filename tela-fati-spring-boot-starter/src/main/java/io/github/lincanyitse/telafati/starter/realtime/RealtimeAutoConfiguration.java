package io.github.lincanyitse.telafati.starter.realtime;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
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
 * OpenAI Realtime 兼容服务端装配：{@code tela.fati.realtime.enabled=true}
 * 且四引擎齐备时,在 {@code /v1/realtime} 暴露 WebSocket 端点。
 * 需要 PCM16 输出的 TTS(Edge TTS 的 MP3 不适用)。
 */
@AutoConfiguration
@ConditionalOnClass(TextWebSocketHandler.class)
@ConditionalOnProperty("tela.fati.realtime.enabled")
@ConditionalOnBean({StreamingVadEngine.class, AsrEngine.class,
        StreamingLlmEngine.class, StreamingTtsEngine.class})
@EnableConfigurationProperties(TelaFatiProperties.class)
@EnableWebSocket
public class RealtimeAutoConfiguration implements WebSocketConfigurer {

    private final RealtimeWebSocketHandler handler;

    public RealtimeAutoConfiguration(StreamingVadEngine vad, AsrEngine asr,
                                     StreamingLlmEngine llm, StreamingTtsEngine tts,
                                     TelaFatiProperties properties,
                                     io.github.lincanyitse.telafati.starter.EngineSessionGuard guard) {
        if (!"pcm16".equalsIgnoreCase(tts.outputEncoding())) {
            throw new IllegalStateException(
                    "realtime 服务端需要 PCM16 输出的 TTS,当前引擎 " + tts.name()
                            + " 输出 " + tts.outputEncoding()
                            + ";请使用 tela.fati.tts.provider=local 或自定义 PCM TTS");
        }
        String apiKey = properties.getRealtime().getApiKey();
        this.handler = new RealtimeWebSocketHandler(vad, asr, llm, tts,
                tts.outputSampleRate(), apiKey == null || apiKey.isEmpty() ? null : apiKey,
                "tela-fati", guard);
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/v1/realtime").setAllowedOrigins("*");
    }
}
