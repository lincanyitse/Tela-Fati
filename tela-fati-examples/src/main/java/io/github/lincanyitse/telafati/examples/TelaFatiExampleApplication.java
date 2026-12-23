package io.github.lincanyitse.telafati.examples;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 示例应用启动入口：自身不含业务逻辑，通过 {@code --tela.fati.demo.*} 启动参数按需激活各演示 Runner （llm / edge-tts / pipeline /
 * vad-asr / codec / voice-chat），详见对应 Runner 的类注释。
 */
@SpringBootApplication
public class TelaFatiExampleApplication {

    public static void main(String[] args) {
        SpringApplication.run(TelaFatiExampleApplication.class, args);
    }
}
