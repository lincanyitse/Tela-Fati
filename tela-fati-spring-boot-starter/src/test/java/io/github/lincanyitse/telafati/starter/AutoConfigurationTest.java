package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.codec.ResampleBackend;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.EdgeTtsEngine;
import io.github.lincanyitse.telafati.local.OllamaLlmEngine;
import io.github.lincanyitse.telafati.local.OpenAiLlmEngine;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.starter.realtime.RealtimeAutoConfiguration;
import io.github.lincanyitse.telafati.starter.realtime.RealtimeWebSocketHandler;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiAutoConfiguration;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiWebSocketHandler;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.AdaptiveVadEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.util.Map;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

class AutoConfigurationTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(TelaFatiAutoConfiguration.class));

    private static AsrEngine fakeAsr() {
        return new AsrEngine() {
            @Override
            public String transcribe(SpeechSegment segment) {
                return "";
            }

            @Override
            public String name() {
                return "fake-asr";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    private static StreamingTtsEngine simplePcmTts() {
        return new StreamingTtsEngine() {
            @Override
            public Flow.Publisher<byte[]> synthesizeStream(
                    String text, Map<String, Object> options) {
                return FlowPublishers.of(new byte[640]);
            }

            @Override
            public String name() {
                return "fake-pcm-tts";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    @Test
    void defaultAssemblyProvidesZeroModelAdaptiveVadAndGuard() {
        runner.run(context -> {
            assertTrue(
                    context.getBeansOfType(StreamingVadEngine.class).values().iterator().next()
                            instanceof AdaptiveVadEngine);
            assertTrue(context.getBean(StreamingLlmEngine.class) instanceof OllamaLlmEngine);
            assertNotNull(context.getBean(EngineSessionGuard.class));
            assertNotNull(context.getBean(EmotionResolver.class));
            assertTrue(
                    context.getBeansOfType(TelaFatiPipeline.class).isEmpty(),
                    "缺 TTS/ASR 时不装配 Pipeline");
        });
    }

    @Test
    void customEnginesAssemblePipelinesAndOpenAiProviderWorks() {
        runner.withBean(AsrEngine.class, AutoConfigurationTest::fakeAsr)
                .withBean(StreamingTtsEngine.class, () -> simplePcmTts())
                .withPropertyValues(
                        "tela.fati.llm.provider=openai",
                        "tela.fati.llm.base-url=http://127.0.0.1:11434",
                        "tela.fati.llm.model=m")
                .run(context -> {
                    assertInstanceOf(
                            OpenAiLlmEngine.class, context.getBean(StreamingLlmEngine.class));
                    assertNotNull(context.getBean(TelaFatiPipeline.class));
                    assertNotNull(context.getBean(VoicePipeline.class));
                });
    }

    @Test
    void edgeTtsMp3OutputCanDriveBothServerHandlersViaPcmAdapter() {
        runner.withPropertyValues("tela.fati.tts.provider=edge")
                .run(context -> {
                    StreamingTtsEngine tts = context.getBean(StreamingTtsEngine.class);
                    assertInstanceOf(EdgeTtsEngine.class, tts);
                    assertEquals("mp3", tts.outputEncoding());
                    // 原项目此处会直接抛异常拒绝 Edge TTS；自研 MP3 解码 + libsoxr 使其开箱可用
                    TelaFatiProperties props = new TelaFatiProperties();
                    StreamingVadEngine vad = new AdaptiveVadEngine(16000);
                    RealtimeWebSocketHandler rt =
                            new RealtimeWebSocketHandler(
                                    vad,
                                    fakeAsr(),
                                    context.getBean(StreamingLlmEngine.class),
                                    tts,
                                    (String) null,
                                    "tela-fati",
                                    new EngineSessionGuard(1),
                                    ResampleBackend.AUTO);
                    XiaozhiWebSocketHandler xz =
                            new XiaozhiWebSocketHandler(
                                    vad,
                                    fakeAsr(),
                                    context.getBean(StreamingLlmEngine.class),
                                    tts,
                                    props,
                                    new EngineSessionGuard(1),
                                    EmotionResolver.keywordHeuristic());
                    assertNotNull(rt);
                    assertNotNull(xz);
                    vad.close();
                });
    }

    @Test
    void serverAutoConfigurationsBackOffCleanlyWhenOptionalLocalModuleMissing() {
        StreamingLlmEngine fakeLlm =
                new StreamingLlmEngine() {
                    @Override
                    public Flow.Publisher<TelaFatiEvent> chatStream(
                            String prompt, Map<String, Object> options) {
                        return FlowPublishers.empty();
                    }

                    @Override
                    public String name() {
                        return "fake-llm";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };
        new WebApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader("io.github.lincanyitse.telafati.local"))
                .withConfiguration(
                        AutoConfigurations.of(
                                TelaFatiAutoConfiguration.class,
                                RealtimeAutoConfiguration.class,
                                XiaozhiAutoConfiguration.class))
                .withBean(AsrEngine.class, AutoConfigurationTest::fakeAsr)
                .withBean(StreamingTtsEngine.class, AutoConfigurationTest::simplePcmTts)
                .withBean(StreamingLlmEngine.class, () -> fakeLlm)
                .withPropertyValues(
                        "tela.fati.realtime.enabled=true", "tela.fati.xiaozhi.enabled=true")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBeansOfType(RealtimeWebSocketHandler.class).isEmpty());
                    assertTrue(context.getBeansOfType(XiaozhiWebSocketHandler.class).isEmpty());
                    assertFalse(context.getBeansOfType(StreamingVadEngine.class).isEmpty());
                });
    }
}
