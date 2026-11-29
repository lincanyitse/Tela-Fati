package io.github.lincanyitse.telafati.starter.xiaozhi;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.starter.EmotionResolver;
import io.github.lincanyitse.telafati.starter.EngineSessionGuard;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

/**
 * xiaozhi-esp32 协议服务端装配：{@code tela.fati.xiaozhi.enabled=true}
 * 且四引擎齐备时,在 {@code /xiaozhi/v1/} 暴露 WebSocket 端点。
 * 需要 PCM16 输出的 TTS(下行将重采样为 24kHz Opus)。
 */
@AutoConfiguration
@ConditionalOnClass(AbstractWebSocketHandler.class)
@ConditionalOnProperty("tela.fati.xiaozhi.enabled")
@ConditionalOnBean({StreamingVadEngine.class, AsrEngine.class,
        StreamingLlmEngine.class, StreamingTtsEngine.class})
@EnableConfigurationProperties(TelaFatiProperties.class)
@EnableWebSocket
public class XiaozhiAutoConfiguration implements WebSocketConfigurer {

    private static final Logger log = LoggerFactory.getLogger(XiaozhiAutoConfiguration.class);

    private final XiaozhiWebSocketHandler handler;

    public XiaozhiAutoConfiguration(StreamingVadEngine vad, AsrEngine asr,
                                    StreamingLlmEngine llm, StreamingTtsEngine tts,
                                    TelaFatiProperties properties, EngineSessionGuard guard,
                                    EmotionResolver emotionResolver) {
        if (!"pcm16".equalsIgnoreCase(tts.outputEncoding())) {
            throw new IllegalStateException(
                    "xiaozhi 服务端需要 PCM16 输出的 TTS,当前引擎 " + tts.name()
                            + " 输出 " + tts.outputEncoding()
                            + ";请使用 tela.fati.tts.provider=local");
        }
        String apiKey = properties.getXiaozhi().getApiKey();
        this.handler = new XiaozhiWebSocketHandler(vad, asr, llm, tts,
                tts.outputSampleRate(), apiKey == null || apiKey.isEmpty() ? null : apiKey,
                properties.getWakeWord(), emotionResolver, guard);
        if (!properties.getWakeWord().getModelDir().isEmpty()) {
            log.info("xiaozhi 服务端唤醒词已启用(realtime 模式): {}",
                    properties.getWakeWord().getModelDir());
        }
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/xiaozhi/v1/").setAllowedOrigins("*");
    }
}
