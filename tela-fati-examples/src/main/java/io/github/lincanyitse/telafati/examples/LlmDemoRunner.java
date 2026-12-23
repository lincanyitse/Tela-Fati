package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * LLM 流式对话 Demo：通过 {@code DemoEngines} 按 provider 选型（默认本地 Ollama，可切 OpenAI 兼容云端），
 * 流式打印回复文本。启动：{@code --tela.fati.demo.llm}（可选配 {@code
 * --tela.fati.demo.ollama.base-url/model}、{@code
 * --tela.fati.demo.llm.provider/base-url/api-key/model}、 {@code --tela.fati.demo.prompt}）；{@code
 * llm.provider} 填 {@code tela.fati.providers} 下的注册名即可使用 DeepSeek/Qwen/Claude 等云端供应商。
 */
@Component
@ConditionalOnProperty("tela.fati.demo.llm")
public class LlmDemoRunner implements CommandLineRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(LlmDemoRunner.class);

    private final TelaFatiProperties telaProperties;

    /** 构造器注入全局配置（读取 providers 注册表）。 */
    public LlmDemoRunner(TelaFatiProperties telaProperties) {
        this.telaProperties = telaProperties;
    }

    @Value("${tela.fati.demo.ollama.base-url:http://localhost:11434}")
    private String ollamaBaseUrl;

    @Value("${tela.fati.demo.ollama.model:qwen2.5:7b}")
    private String ollamaModel;

    @Value("${tela.fati.demo.llm.provider:ollama}")
    private String provider;

    @Value("${tela.fati.demo.llm.base-url:}")
    private String llmBaseUrl;

    @Value("${tela.fati.demo.llm.api-key:}")
    private String llmApiKey;

    @Value("${tela.fati.demo.llm.model:}")
    private String llmModel;

    @Value("${tela.fati.demo.prompt:用一句话向一位 Java 开发者介绍自研音频编解码与语音流水线。}")
    private String prompt;

    @Override
    public void run(String... args) throws Exception {
        StreamingLlmEngine llm =
                DemoEngines.createLlm(
                        provider,
                        ollamaBaseUrl,
                        ollamaModel,
                        llmBaseUrl,
                        llmApiKey,
                        llmModel,
                        telaProperties.getProviders());
        LOGGER.info("连接 {} ({})，提问: {}", llm.name(), provider, prompt);

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        try (llm) {
            llm.chatStream(prompt, Map.of())
                    .subscribe(
                            new Flow.Subscriber<>() {
                                @Override
                                public void onSubscribe(Flow.Subscription subscription) {
                                    subscription.request(Long.MAX_VALUE);
                                }

                                @Override
                                public void onNext(TelaFatiEvent event) {
                                    if (event instanceof TextEvent t) {
                                        System.out.print(t.text());
                                        System.out.flush();
                                    }
                                }

                                @Override
                                public void onError(Throwable throwable) {
                                    error.set(throwable);
                                    done.countDown();
                                }

                                @Override
                                public void onComplete() {
                                    done.countDown();
                                }
                            });
            done.await();
        }
        System.out.println();
        if (error.get() != null) LOGGER.error("LLM 调用失败: {}", error.get().getMessage());
    }
}
