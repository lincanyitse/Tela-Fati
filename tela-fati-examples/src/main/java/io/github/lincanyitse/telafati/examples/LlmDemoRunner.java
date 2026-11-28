package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.OllamaLlmEngine;
import io.github.lincanyitse.telafati.local.OpenAiLlmEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.ConnectException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ollama 流式对话 Demo：控制台实时打印 LLM 输出增量。
 *
 * <p>启动参数：{@code --tela.fati.demo.llm=true}
 * 可选：{@code --tela.fati.demo.ollama.base-url=...}、{@code --tela.fati.demo.ollama.model=...}、
 * {@code --tela.fati.demo.prompt=...}</p>
 */
@Component
@ConditionalOnProperty("tela.fati.demo.llm")
public class LlmDemoRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(LlmDemoRunner.class);

    @Value("${tela.fati.demo.ollama.base-url:http://localhost:11434}")
    private String baseUrl;

    @Value("${tela.fati.demo.ollama.model:qwen2.5:7b}")
    private String model;

    /** ollama（默认）或 openai（OpenAI 兼容云端） */
    @Value("${tela.fati.demo.llm.provider:ollama}")
    private String llmProvider;

    @Value("${tela.fati.demo.llm.base-url:}")
    private String llmBaseUrl;

    @Value("${tela.fati.demo.llm.api-key:}")
    private String llmApiKey;

    @Value("${tela.fati.demo.prompt:用一句话向一位 Java 开发者介绍 Tela Fati}")
    private String prompt;

    @Override
    public void run(String... args) throws Exception {
        StreamingLlmEngine engine = "openai".equals(llmProvider)
                ? new OpenAiLlmEngine(llmBaseUrl.isEmpty() ? "https://api.openai.com" : llmBaseUrl,
                llmApiKey, model)
                : new OllamaLlmEngine(baseUrl, model);
        log.info("连接 {}（{}），模型 {}，提问：{}",
                engine.name(), "openai".equals(llmProvider) ? llmBaseUrl : baseUrl, model, prompt);

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        StringBuilder accumulated = new StringBuilder();

        try (StreamingLlmEngine llm = engine) {
            llm.chatStream(prompt, Map.of()).subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(TelaFatiEvent event) {
                    if (event instanceof TextEvent textEvent) {
                        accumulated.append(textEvent.text());
                        System.out.print(textEvent.text());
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
        Throwable failure = error.get();
        if (failure != null) {
            if (failure instanceof ConnectException) {
                log.error("无法连接 Ollama（{}）。请先启动 Ollama 服务并拉取模型：ollama pull {}", baseUrl, model);
            } else {
                log.error("LLM 流式输出失败", failure);
            }
            return;
        }
        log.info("流式输出完成，共 {} 字符", accumulated.length());
    }
}
