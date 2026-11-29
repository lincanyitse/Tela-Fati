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
 * 多轮对话会话：维护 system 提示词与 user/assistant 历史，
 * 每轮请求携带历史快照，流结束后把 assistant 回复写入历史。
 * 超出 {@code maxHistoryTurns} 时丢弃最旧的轮次。线程安全（按轮串行使用）。
 */
public final class ChatSession {

    /** 默认保留的最大历史轮数（一问一答为一轮） */
    public static final int DEFAULT_MAX_HISTORY_TURNS = 10;

    private final StreamingLlmEngine llm;
    private volatile String systemPrompt;
    private final int maxHistoryTurns;
    private final List<Map<String, String>> history = new ArrayList<>();

    public ChatSession(StreamingLlmEngine llm) {
        this(llm, null, DEFAULT_MAX_HISTORY_TURNS);
    }

    public ChatSession(StreamingLlmEngine llm, String systemPrompt, int maxHistoryTurns) {
        this.llm = Objects.requireNonNull(llm, "llm must not be null");
        this.systemPrompt = systemPrompt;
        if (maxHistoryTurns <= 0) {
            throw new IllegalArgumentException("maxHistoryTurns must be positive");
        }
        this.maxHistoryTurns = maxHistoryTurns;
    }

    /** 阻塞对话一轮，返回完整回复并写入历史。 */
    public String chat(String userText) {
        String reply = llm.chat(userText, turnOptions());
        appendTurn(userText, reply);
        return reply;
    }

    /** 流式对话一轮；流正常完成后把累计回复写入历史（onError 不记录）。 */
    public Flow.Publisher<TelaFatiEvent> chatStream(String userText) {
        Objects.requireNonNull(userText, "userText must not be null");
        return subscriber -> llm.chatStream(userText, turnOptions())
                .subscribe(new RecordingSubscriber(subscriber, userText));
    }

    /** 当前历史快照（不含 system）。 */
    public synchronized List<Map<String, String>> history() {
        return List.copyOf(history);
    }

    /** 运行时更新系统提示（如 Realtime 的 session.update），下一轮生效。 */
    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    private synchronized Map<String, Object> turnOptions() {
        Map<String, Object> options = new LinkedHashMap<>();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            options.put("system", systemPrompt);
        }
        if (!history.isEmpty()) {
            options.put("messages", List.copyOf(history));
        }
        return options;
    }

    private synchronized void appendTurn(String userText, String reply) {
        history.add(Map.of("role", "user", "content", userText));
        history.add(Map.of("role", "assistant", "content", reply));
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
            if (event instanceof TextEvent textEvent) {
                assistant.append(textEvent.text());
            }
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
