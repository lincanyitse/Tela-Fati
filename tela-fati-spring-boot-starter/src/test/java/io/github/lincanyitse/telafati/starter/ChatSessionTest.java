package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatSessionTest {

    /** 固定回复的 fake LLM,记录每次调用的 options。 */
    private static final class FakeLlm implements StreamingLlmEngine {
        final List<Map<String, Object>> captured = new ArrayList<>();
        String reply = "你好呀";

        @Override
        public Flow.Publisher<TelaFatiEvent> chatStream(String prompt, Map<String, Object> options) {
            captured.add(options);
            return FlowPublishers.fromIterable(List.of(
                    new LlmDeltaEvent(reply.substring(0, 1)),
                    new LlmDeltaEvent(reply.substring(1))));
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
        public void close() {
        }
    }

    @Test
    void systemPromptInjectedAndNoHistoryOnFirstTurn() {
        FakeLlm llm = new FakeLlm();
        ChatSession session = new ChatSession(llm, "你是语音助手", 10);
        session.chat("你好");
        Map<String, Object> options = llm.captured.get(0);
        assertEquals("你是语音助手", options.get("system"));
        assertFalse(options.containsKey("messages"));
    }

    @Test
    void historyAccumulatesAcrossTurns() {
        FakeLlm llm = new FakeLlm();
        ChatSession session = new ChatSession(llm);
        session.chat("第一问");
        session.chat("第二问");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> messages =
                (List<Map<String, String>>) llm.captured.get(1).get("messages");
        assertEquals(2, messages.size());
        assertEquals("user", messages.get(0).get("role"));
        assertEquals("第一问", messages.get(0).get("content"));
        assertEquals("assistant", messages.get(1).get("role"));
        assertEquals("你好呀", messages.get(1).get("content"));
    }

    @Test
    void assistantReplyRecordedAfterStreamCompletes() {
        FakeLlm llm = new FakeLlm();
        ChatSession session = new ChatSession(llm);
        List<TelaFatiEvent> events = FlowCollectors.collectList(session.chatStream("问题"));
        assertEquals(2, events.size());
        List<Map<String, String>> history = session.history();
        assertEquals(2, history.size());
        assertEquals("问题", history.get(0).get("content"));
        assertEquals("你好呀", history.get(1).get("content"));
    }

    @Test
    void historyTruncatedBeyondMaxTurns() {
        FakeLlm llm = new FakeLlm();
        ChatSession session = new ChatSession(llm, null, 1);
        session.chat("第一问");
        session.chat("第二问");
        List<Map<String, String>> history = session.history();
        assertEquals(2, history.size());
        assertEquals("第二问", history.get(0).get("content"));
        assertTrue(llm.captured.get(1).containsKey("messages"));
    }
}
