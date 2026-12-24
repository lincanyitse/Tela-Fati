package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.text.SentenceSplitter;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/**
 * 边想边说流水线：LLM 流式输出实时分句，逐句送 TTS 合成并下发音频块（句级串行形成天然反压）。 相比原版支持取消时下级同时取消 LLM 与当前 TTS 订阅，打断可即时中断当前句合成收集。
 */
public final class TelaFatiPipeline {

    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine tts;
    private final int maxSentenceLength;

    /**
     * 创建流水线，分句最大长度取 {@code SentenceSplitter.DEFAULT_MAX_LENGTH}。
     *
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     */
    public TelaFatiPipeline(StreamingLlmEngine llm, StreamingTtsEngine tts) {
        this(llm, tts, SentenceSplitter.DEFAULT_MAX_LENGTH);
    }

    /**
     * 创建流水线。
     *
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     * @param maxSentenceLength 单句最大长度（字符数），必须为正
     * @throws IllegalArgumentException 当 {@code maxSentenceLength} 非正时
     */
    public TelaFatiPipeline(StreamingLlmEngine llm, StreamingTtsEngine tts, int maxSentenceLength) {
        this.llm = Objects.requireNonNull(llm, "llm");
        this.tts = Objects.requireNonNull(tts, "tts");
        if (maxSentenceLength <= 0)
            throw new IllegalArgumentException("maxSentenceLength must be positive");
        this.maxSentenceLength = maxSentenceLength;
    }

    /**
     * 边想边说：LLM 流式输出实时分句并逐句送 TTS 合成。
     *
     * @param prompt 用户输入文本
     * @return TTS 音频字节块流，编码取决于注入的 {@code StreamingTtsEngine}（如 PCM16 或 MP3）
     */
    public Flow.Publisher<byte[]> speak(String prompt) {
        return speak(prompt, Map.of(), Map.of());
    }

    /**
     * 边想边说并携带多轮会话：经 {@link ChatSession#chatStream(String)} 携带历史、回写历史。
     *
     * @param prompt 用户输入文本
     * @param session 多轮对话会话
     * @return TTS 音频字节块流，编码取决于注入的 {@code StreamingTtsEngine}
     */
    public Flow.Publisher<byte[]> speak(String prompt, ChatSession session) {
        Objects.requireNonNull(session, "session");
        return speakEvents(session.chatStream(prompt), Map.of(), null);
    }

    /**
     * 边想边说并显式传递 LLM/TTS 选项（无多轮历史）。
     *
     * @param prompt 用户输入文本
     * @param llmOptions LLM 选项（{@code null} 视为空），透传底层引擎
     * @param ttsOptions TTS 选项（{@code null} 视为空），透传底层引擎
     * @return TTS 音频字节块流，编码取决于注入的 {@code StreamingTtsEngine}
     */
    public Flow.Publisher<byte[]> speak(
            String prompt, Map<String, Object> llmOptions, Map<String, Object> ttsOptions) {
        Objects.requireNonNull(prompt, "prompt");
        Map<String, Object> llmOpts = llmOptions == null ? Map.of() : llmOptions;
        return speakEvents(llm.chatStream(prompt, llmOpts), ttsOptions, null);
    }

    /**
     * 直接消费一段 LLM 事件流做分句 TTS 合成，同时把每个事件（含 {@code ToolCallEvent}、{@code LlmDoneEvent} 等非文本事件）透传给监听器。
     * 供 Realtime 等需要感知工具调用事件的协议端点复用；取消外层订阅同样级联取消 LLM 与当前句 TTS。
     *
     * @param llmEvents LLM 事件发布者
     * @param ttsOptions 传给 TTS 的选项（{@code null} 视为空 Map）
     * @param eventListener 非空时逐事件回调（在分句合成之前触发；{@code null} 忽略）
     * @return TTS 音频字节块流
     */
    public Flow.Publisher<byte[]> speakEvents(
            Flow.Publisher<TelaFatiEvent> llmEvents,
            Map<String, Object> ttsOptions,
            Consumer<TelaFatiEvent> eventListener) {
        Objects.requireNonNull(llmEvents, "llmEvents");
        Map<String, Object> ttsOpts = ttsOptions == null ? Map.of() : ttsOptions;
        return subscriber ->
                llmEvents.subscribe(
                        new SentenceSpeech(
                                tts, subscriber, ttsOpts, maxSentenceLength, eventListener));
    }
}
