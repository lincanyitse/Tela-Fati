package io.github.lincanyitse.telafati.starter.xiaozhi;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.starter.EmotionResolver;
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
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

/**
 * xiaozhi-esp32 协议服务端装配：{@code tela.fati.xiaozhi.enabled=true} 且四引擎齐备时开启。 支持 MP3 输出的 TTS（如 Edge
 * TTS）经自研解码与重采样自动转 PCM 后编码为 Opus 下行。
 */
@AutoConfiguration(after = TelaFatiAutoConfiguration.class)
@ConditionalOnClass(
        value = AbstractWebSocketHandler.class,
        name = "io.github.lincanyitse.telafati.local.PcmTtsEngine")
@ConditionalOnProperty(prefix = "tela.fati.xiaozhi", name = "enabled", havingValue = "true")
@ConditionalOnBean({
    StreamingVadEngine.class,
    AsrEngine.class,
    StreamingLlmEngine.class,
    StreamingTtsEngine.class
})
@EnableConfigurationProperties(TelaFatiProperties.class)
@EnableWebSocket
public class XiaozhiAutoConfiguration implements WebSocketConfigurer {

    private final XiaozhiWebSocketHandler handler;

    /**
     * 创建装配器：构建 {@link XiaozhiWebSocketHandler} 并注册 {@code /xiaozhi/v1/} 端点。
     *
     * @param vad 流式 VAD 引擎
     * @param asr ASR 引擎
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     * @param properties 配置属性（codec / xiaozhi / wake-word）
     * @param guard 引擎会话守卫（并发上限）
     * @param emotionResolver 情感解析器（xiaozhi llm 事件 emotion 字段）
     */
    public XiaozhiAutoConfiguration(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            TelaFatiProperties properties,
            EngineSessionGuard guard,
            EmotionResolver emotionResolver) {
        this.handler =
                new XiaozhiWebSocketHandler(vad, asr, llm, tts, properties, guard, emotionResolver);
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/xiaozhi/v1/").setAllowedOrigins("*");
    }
}
