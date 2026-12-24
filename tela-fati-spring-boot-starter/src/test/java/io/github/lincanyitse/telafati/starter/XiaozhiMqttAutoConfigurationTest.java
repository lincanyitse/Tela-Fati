package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.mqtt.broker.MqttAuthResult;
import io.github.lincanyitse.telafati.mqtt.broker.MqttAuthenticator;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacketCodec;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiMqttAutoConfiguration;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiMqttGateway;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.SmartLifecycle;

class XiaozhiMqttAutoConfigurationTest {

    private ApplicationContextRunner baseRunner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(XiaozhiMqttAutoConfiguration.class))
                .withBean(StreamingVadEngine.class, () -> stub(StreamingVadEngine.class))
                .withBean(AsrEngine.class, () -> stub(AsrEngine.class))
                .withBean(StreamingLlmEngine.class, () -> stub(StreamingLlmEngine.class))
                .withBean(StreamingTtsEngine.class, () -> stub(StreamingTtsEngine.class))
                .withBean(EngineSessionGuard.class, () -> new EngineSessionGuard(4))
                .withBean(EmotionResolver.class, EmotionResolver::keywordHeuristic)
                .withPropertyValues(
                        "tela.fati.xiaozhi.mqtt.bind-address=127.0.0.1",
                        "tela.fati.xiaozhi.mqtt.port=0",
                        "tela.fati.xiaozhi.mqtt.udp-port=0",
                        "tela.fati.xiaozhi.mqtt.public-host=127.0.0.1");
    }

    @Test
    void disabledByDefaultAndEnabledCreatesNonNullLifecycleBean() {
        baseRunner()
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertFalse(
                            context.containsBean("xiaozhiMqttGateway"),
                            "默认 enabled=false 不创建网关 Bean");
                });

        baseRunner()
                .withPropertyValues("tela.fati.xiaozhi.mqtt.enabled=true")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.containsBean("xiaozhiMqttGateway"));
                    SmartLifecycle bean = (SmartLifecycle) context.getBean("xiaozhiMqttGateway");
                    assertNotNull(bean);
                    assertInstanceOf(XiaozhiMqttGateway.class, bean);
                    assertTrue(bean.isRunning(), "启动后 isRunning 为 true");
                    bean.stop();
                    assertFalse(bean.isRunning(), "stop() 后 isRunning 变为 false");
                    bean.stop(); // 幂等不抛异常
                });
    }

    @Test
    void optionalMqttModuleAbsentIsClassLoadingSafe() {
        baseRunner()
                .withPropertyValues("tela.fati.xiaozhi.mqtt.enabled=true")
                .withClassLoader(new FilteredClassLoader("io.github.lincanyitse.telafati.mqtt"))
                .run(context -> {
                    assertNull(
                            context.getStartupFailure(),
                            "mqtt 模块缺席时上下文必须正常启动: " + context.getStartupFailure());
                    assertFalse(
                            context.containsBean("xiaozhiMqttGateway"),
                            "@ConditionalOnClass 拦截后不创建 Bean");
                });
    }

    @Test
    void customAuthenticatorBeanOverridesConfiguredStaticCredentials() {
        MqttAuthenticator allowAllCustom = ctx -> MqttAuthResult.allow();
        baseRunner()
                .withPropertyValues(
                        "tela.fati.xiaozhi.mqtt.enabled=true",
                        "tela.fati.xiaozhi.mqtt.username=static-user",
                        "tela.fati.xiaozhi.mqtt.password=static-pass")
                .withBean(MqttAuthenticator.class, () -> allowAllCustom)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    XiaozhiMqttGateway gw = context.getBean(XiaozhiMqttGateway.class);
                    int port = gw.mqttPort();
                    assertTrue(port > 0);
                    // 携带与静态配置不同的凭据，因自定义 Bean 放行所以握手成功（CONNACK 00 00）
                    try (Socket s = new Socket("127.0.0.1", port)) {
                        s.setSoTimeout(3000);
                        byte[] connect =
                                buildMinimalConnect(
                                        "custom-auth-client", "wrong-static", "wrong-pw");
                        OutputStream out = s.getOutputStream();
                        out.write(connect);
                        out.flush();
                        byte[] ack = new byte[4];
                        int off = 0;
                        while (off < 4) {
                            int r = s.getInputStream().read(ack, off, 4 - off);
                            assertTrue(r > 0);
                            off += r;
                        }
                        assertArrayEquals(new byte[] {0x20, 0x02, 0x00, 0x00}, ack);
                    } catch (Exception e) {
                        fail("自定义 MqttAuthenticator 放行时 CONNECT 应成功", e);
                    }
                });
    }

    @Test
    void optionalLocalModuleAbsentIsClassLoadingSafe() {
        baseRunner()
                .withPropertyValues("tela.fati.xiaozhi.mqtt.enabled=true")
                .withClassLoader(new FilteredClassLoader("io.github.lincanyitse.telafati.local"))
                .run(context -> {
                    assertNull(
                            context.getStartupFailure(),
                            "local 模块缺席时上下文必须正常启动: " + context.getStartupFailure());
                    assertFalse(
                            context.containsBean("xiaozhiMqttGateway"),
                            "@ConditionalOnClass 拦截后不创建 Bean");
                });
    }

    private static byte[] buildMinimalConnect(String clientId, String user, String pass) {
        return MqttPacketCodec.encode(
                new MqttPacket.Connect(
                        clientId,
                        user,
                        pass == null ? null : pass.getBytes(StandardCharsets.UTF_8),
                        true,
                        60,
                        null));
    }

    @SuppressWarnings("unchecked")
    private static <T> T stub(Class<T> type) {
        return (T)
                Proxy.newProxyInstance(
                        type.getClassLoader(),
                        new Class<?>[] {type},
                        (proxy, method, args) -> {
                            return switch (method.getName()) {
                                case "isRunning" -> true;
                                case "name" -> "mock-" + type.getSimpleName();
                                case "toString" -> "Mock(" + type.getSimpleName() + ")";
                                case "hashCode" -> System.identityHashCode(proxy);
                                case "equals" -> proxy == args[0];
                                default -> null;
                            };
                        });
    }
}
