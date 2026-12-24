package io.github.lincanyitse.telafati.starter.xiaozhi;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.mqtt.broker.MqttAuthenticator;
import io.github.lincanyitse.telafati.starter.EmotionResolver;
import io.github.lincanyitse.telafati.starter.EngineSessionGuard;
import io.github.lincanyitse.telafati.starter.TelaFatiAutoConfiguration;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;

/**
 * xiaozhi MQTT + UDP 传输桥自动装配（默认关闭）：配置 {@code tela.fati.xiaozhi.mqtt.enabled=true}、 四引擎 Bean 齐备且
 * classpath 存在 {@code tela-fati-mqtt} 与 {@code tela-fati-local}（会话核心使用 {@code PcmTtsEngine}
 * 归一化下行音频）时启动内嵌 MQTT Broker 与 UDP 音频网关。可与 {@code /xiaozhi/v1/} WebSocket 端点同时启用并共享会话并发守卫。
 */
@AutoConfiguration(after = TelaFatiAutoConfiguration.class)
@EnableConfigurationProperties(TelaFatiProperties.class)
public class XiaozhiMqttAutoConfiguration {

    /**
     * 创建并启动 MQTT+UDP 网关生命周期 Bean（返回类型使用 Spring 接口，optional 模块缺席时不触碰实现类加载）。
     *
     * @param vad 流式 VAD 引擎
     * @param asr ASR 引擎
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     * @param properties 配置属性
     * @param guard 引擎会话守卫
     * @param emotionResolver 情感解析器
     * @param beanFactory BeanFactory（用于查找可选自定义 MqttAuthenticator Bean）
     * @return 生命周期 Bean
     */
    @Bean(destroyMethod = "stop")
    @ConditionalOnMissingBean(name = "xiaozhiMqttGateway")
    @ConditionalOnClass(
            name = {
                "io.github.lincanyitse.telafati.mqtt.broker.MqttServer",
                "io.github.lincanyitse.telafati.local.PcmTtsEngine"
            })
    @ConditionalOnProperty(
            prefix = "tela.fati.xiaozhi.mqtt",
            name = "enabled",
            havingValue = "true")
    @ConditionalOnBean({
        StreamingVadEngine.class,
        AsrEngine.class,
        StreamingLlmEngine.class,
        StreamingTtsEngine.class
    })
    public SmartLifecycle xiaozhiMqttGateway(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            TelaFatiProperties properties,
            EngineSessionGuard guard,
            EmotionResolver emotionResolver,
            ConfigurableListableBeanFactory beanFactory) {
        // optional mqtt 类型仅在方法体内作为局部变量使用；配置类签名/字段零 mqtt 类型
        MqttAuthenticator custom =
                beanFactory.getBeanProvider(MqttAuthenticator.class).getIfUnique();
        return new XiaozhiMqttGateway(
                vad, asr, llm, tts, properties, guard, emotionResolver, custom);
    }
}
