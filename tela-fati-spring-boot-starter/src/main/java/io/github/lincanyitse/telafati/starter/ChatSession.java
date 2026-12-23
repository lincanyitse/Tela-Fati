package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * 多轮对话会话：维护 system 提示词与 user/assistant 历史，每轮请求携带历史快照， 流正常完成后把 assistant 回复写入历史（onError
 * 或主动取消不写历史）。超出轮数丢弃最旧一轮。
 */
public final class ChatSession {

    /** 默认最大历史轮数（一轮 = user + assistant 两条消息）。 */
    public static final int DEFAULT_MAX_HISTORY_TURNS = 10;

    private final StreamingLlmEngine llm;
    private volatile String systemPrompt;
    private final int maxHistoryTurns;
    private final List<Map<String, String>> history = new ArrayList<>();

    /**
     * 创建会话：无 system 提示词，历史轮数取 {@link #DEFAULT_MAX_HISTORY_TURNS}。
     *
     * @param llm 流式 LLM 引擎
     */
    public ChatSession(StreamingLlmEngine llm) {
        this(llm, null, DEFAULT_MAX_HISTORY_TURNS);
    }

    /**
     * 创建会话。
     *
     * @param llm 流式 LLM 引擎
     * @param systemPrompt system 提示词（{@code null} 表示不注入）
     * @param maxHistoryTurns 最大历史轮数，必须为正
     * @throws IllegalArgumentException 当 {@code maxHistoryTurns} 非正时
     */
    public ChatSession(StreamingLlmEngine llm, String systemPrompt, int maxHistoryTurns) {
        this.llm = Objects.requireNonNull(llm, "llm");
        this.systemPrompt = systemPrompt;
        if (maxHistoryTurns <= 0)
            throw new IllegalArgumentException("maxHistoryTurns must be positive");
        this.maxHistoryTurns = maxHistoryTurns;
    }

    /**
     * 阻塞式单轮对话：携带历史快照请求 LLM，正常返回后把本轮 user/assistant 消息写入历史。
     *
     * @param userText 用户输入文本
     * @return assistant 完整回复文本
     */
    public String chat(String userText) {
        String reply = llm.chat(userText, turnOptions());
        appendTurn(userText, reply);
        return reply;
    }

    /**
     * 流式单轮对话：携带历史快照请求 LLM，流正常完成后把 assistant 回复写入历史 （onError 或下游主动取消不写历史）。
     *
     * @param userText 用户输入文本
     * @return 事件流（文本增量等），元素类型见 {@code TelaFatiEvent}
     */
    public Flow.Publisher<TelaFatiEvent> chatStream(String userText) {
        Objects.requireNonNull(userText, "userText");
        return subscriber ->
                llm.chatStream(userText, turnOptions())
                        .subscribe(new RecordingSubscriber(subscriber, userText));
    }

    /**
     * 返回历史消息的不可变快照（user/assistant 交替，超出轮数的最旧消息已被丢弃）。
     *
     * @return 历史消息列表，只读
     */
    public synchronized List<Map<String, String>> history() {
        List<Map<String, String>> copy = new ArrayList<>(history.size());
        for (Map<String, String> m : history) copy.add(Map.copyOf(m));
        return List.copyOf(copy);
    }

    /**
     * 更新 system 提示词，从下一轮请求起生效。
     *
     * @param systemPrompt 新的 system 提示词（{@code null} 或空串表示不注入）
     */
    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    private synchronized Map<String, Object> turnOptions() {
        Map<String, Object> options = new LinkedHashMap<>();
        if (systemPrompt != null && !systemPrompt.isEmpty()) options.put("system", systemPrompt);
        if (!history.isEmpty()) options.put("messages", history());
        return options;
    }

    private synchronized void appendTurn(String userText, String reply) {
        history.add(Map.of("role", "user", "content", userText));
        history.add(Map.of("role", "assistant", "content", reply == null ? "" : reply));
        while (history.size() > maxHistoryTurns * 2) {
            history.remove(0);
            history.remove(0);
        }
    }

    private final class RecordingSubscriber implements Flow.Subscriber<TelaFatiEvent> {
        private final Flow.Subscriber<? super TelaFatiEvent> downstream;
        private final String userText;
        private final StringBuilder assistant = new StringBuilder();

        RecordingSubscriber(Flow.Subscriber<? super TelaFatiEvent> downstream, String userText) {
            this.downstream = downstream;
            this.userText = userText;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            downstream.onSubscribe(subscription);
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(TelaFatiEvent event) {
            if (event instanceof TextEvent t) assistant.append(t.text());
            downstream.onNext(event);
        }

        @Override
        public void onError(Throwable throwable) {
            downstream.onError(throwable);
        }

        @Override
        public void onComplete() {
            appendTurn(userText, assistant.toString());
            downstream.onComplete();
        }
    }
}
