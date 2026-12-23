package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.CosyVoiceWsTtsEngine;
import io.github.lincanyitse.telafati.local.ParaformerWsAsrEngine;
import io.github.lincanyitse.telafati.local.PunctuatingAsrEngine;
import io.github.lincanyitse.telafati.local.PunctuationRestorer;
import io.github.lincanyitse.telafati.local.QwenRealtimeAsrEngine;
import io.github.lincanyitse.telafati.local.QwenRealtimeTtsEngine;
import io.github.lincanyitse.telafati.starter.realtime.RealtimeAutoConfiguration;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiAutoConfiguration;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

class ProviderAutoConfigurationTest {

    private HttpServer server;
    private String baseUrl;
    private static final byte[] PCM_BYTES = new byte[4800];

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/chat/completions",
                ex -> {
                    byte[] body =
                            ("data: {\"choices\":[{\"delta\":{\"content\":\"云端回复\"}}]}\n\ndata: [DONE]\n\n")
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                    ex.sendResponseHeaders(200, 0);
                    ex.getResponseBody().write(body);
                    ex.close();
                });
        server.createContext(
                "/v1/audio/transcriptions",
                ex -> {
                    byte[] body = "{\"text\":\"今天天气很好\"}".getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, body.length);
                    ex.getResponseBody().write(body);
                    ex.close();
                });
        server.createContext(
                "/v1/audio/speech",
                ex -> {
                    ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    ex.sendResponseHeaders(200, PCM_BYTES.length);
                    ex.getResponseBody().write(PCM_BYTES);
                    ex.close();
                });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void mapRegistryAssemblesCloudEnginesPipelinesAndProtocolEndpoints() {
        new WebApplicationContextRunner()
                .withConfiguration(
                        AutoConfigurations.of(
                                TelaFatiAutoConfiguration.class,
                                RealtimeAutoConfiguration.class,
                                XiaozhiAutoConfiguration.class))
                .withPropertyValues(
                        "tela.fati.providers.my-llm.type=openai-llm",
                        "tela.fati.providers.my-llm.base_url=" + baseUrl + "/v1",
                        "tela.fati.providers.my-llm.apiKey=sk-map-test",
                        "tela.fati.providers.my-llm.model=test-model",
                        "tela.fati.llm.provider=my-llm",
                        "tela.fati.providers.my-asr.type=openai-asr",
                        "tela.fati.providers.my-asr.base-url=" + baseUrl,
                        "tela.fati.providers.my-asr.model=whisper-1",
                        "tela.fati.asr.provider=my-asr",
                        "tela.fati.providers.my-tts.type=openai-tts",
                        "tela.fati.providers.my-tts.base-url=" + baseUrl,
                        "tela.fati.providers.my-tts.response-format=pcm",
                        "tela.fati.tts.provider=my-tts",
                        "tela.fati.realtime.enabled=true",
                        "tela.fati.xiaozhi.enabled=true")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    StreamingLlmEngine llm = context.getBean(StreamingLlmEngine.class);
                    AsrEngine asr = context.getBean(AsrEngine.class);
                    StreamingTtsEngine tts = context.getBean(StreamingTtsEngine.class);

                    assertEquals("云端回复", llm.chat("hi", null));
                    assertEquals(
                            "今天天气很好",
                            asr.transcribe(new SpeechSegment(new byte[640], 16000, 0, 20)));
                    assertArrayEquals(PCM_BYTES, tts.synthesize("你好", null));

                    assertNotNull(context.getBean(VoicePipeline.class));
                    assertNotNull(context.getBean(TelaFatiPipeline.class));
                    assertNotNull(context.getBean(RealtimeAutoConfiguration.class));
                    assertNotNull(context.getBean(XiaozhiAutoConfiguration.class));
                });
    }

    @Test
    void webSocketProviderTypesAssembleLazilyWithoutConnectingOrModels() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TelaFatiAutoConfiguration.class))
                .withPropertyValues(
                        "tela.fati.providers.qwen-ws-tts.type=dashscope-realtime-tts",
                        "tela.fati.providers.qwen-ws-tts.api-key=sk-ws",
                        "tela.fati.tts.provider=qwen-ws-tts")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertInstanceOf(
                            QwenRealtimeTtsEngine.class, context.getBean(StreamingTtsEngine.class));
                    assertTrue(
                            context.getBeansOfType(AsrEngine.class).isEmpty(), "未配 ASR 时不应装配 ASR");
                });

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TelaFatiAutoConfiguration.class))
                .withPropertyValues(
                        "tela.fati.providers.cosy-ws.type=dashscope-ws-tts",
                        "tela.fati.providers.cosy-ws.api-key=sk-ws",
                        "tela.fati.tts.provider=cosy-ws")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertInstanceOf(
                            CosyVoiceWsTtsEngine.class, context.getBean(StreamingTtsEngine.class));
                });

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TelaFatiAutoConfiguration.class))
                .withPropertyValues(
                        "tela.fati.providers.qwen-ws-asr.type=dashscope-realtime-asr",
                        "tela.fati.providers.qwen-ws-asr.api-key=sk-ws",
                        "tela.fati.asr.provider=qwen-ws-asr")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertInstanceOf(QwenRealtimeAsrEngine.class, context.getBean(AsrEngine.class));
                    assertNotNull(context.getBean(StreamingLlmEngine.class), "默认 LLM 仍按 ollama 装配");
                });

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TelaFatiAutoConfiguration.class))
                .withPropertyValues(
                        "tela.fati.providers.pf-ws.type=paraformer-ws-asr",
                        "tela.fati.providers.pf-ws.api-key=sk-ws",
                        "tela.fati.asr.provider=pf-ws")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertInstanceOf(ParaformerWsAsrEngine.class, context.getBean(AsrEngine.class));
                });
    }

    @Test
    void punctuationWithCustomRestorerBeanWrapsRegistryAsrWithoutModel() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TelaFatiAutoConfiguration.class))
                .withBean(PunctuationRestorer.class, () -> text -> text + "。")
                .withPropertyValues(
                        "tela.fati.providers.asr1.type=openai-asr",
                        "tela.fati.providers.asr1.base-url=" + baseUrl,
                        "tela.fati.asr.provider=asr1",
                        "tela.fati.punctuation.enabled=true")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    AsrEngine asr = context.getBean(AsrEngine.class);
                    assertInstanceOf(PunctuatingAsrEngine.class, asr);
                    assertEquals(
                            "今天天气很好。",
                            asr.transcribe(new SpeechSegment(new byte[640], 16000, 0, 20)));
                });
    }

    @Test
    void punctuationMissingModelPathAndUnknownProviderFailFastNotNullBean() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TelaFatiAutoConfiguration.class))
                .withPropertyValues(
                        "tela.fati.providers.asr1.type=openai-asr",
                        "tela.fati.providers.asr1.base-url=" + baseUrl,
                        "tela.fati.asr.provider=asr1",
                        "tela.fati.punctuation.enabled=true")
                .run(context -> {
                    Throwable failure = context.getStartupFailure();
                    assertNotNull(failure, "开启标点但未配 model-path 且未提供 Bean 时必须启动失败");
                    String chain = exceptionChainText(failure);
                    assertTrue(chain.contains("model-path"), chain);
                });

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TelaFatiAutoConfiguration.class))
                .withPropertyValues("tela.fati.llm.provider=does-not-exist")
                .run(context -> {
                    Throwable failure = context.getStartupFailure();
                    assertNotNull(failure, "未知 llm.provider 必须抛出明确异常而不是注册 NullBean");
                    assertTrue(exceptionChainText(failure).contains("does-not-exist"));
                });
    }

    private static String exceptionChainText(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = t;
        while (cur != null) {
            if (cur.getMessage() != null) sb.append(cur.getMessage()).append('\n');
            cur = cur.getCause();
        }
        return sb.toString();
    }
}
