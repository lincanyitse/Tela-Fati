package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.ToolCallEvent;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

class ChatSessionAndPipelineTest {

    private static final class FakeLlm implements StreamingLlmEngine {
        final List<Map<String, Object>> captured = new ArrayList<>();
        String reply = "你好呀";

        @Override
        public Flow.Publisher<TelaFatiEvent> chatStream(
                String prompt, Map<String, Object> options) {
            captured.add(options);
            int mid = reply.length() / 2;
            return FlowPublishers.of(
                    new LlmDeltaEvent(reply.substring(0, mid)),
                    new LlmDeltaEvent(reply.substring(mid)));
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
    }

    @Test
    void chatSessionHistoryAndTruncationAndStreaming() {
        FakeLlm llm = new FakeLlm();
        ChatSession session = new ChatSession(llm, "你是语音助手", 1);
        session.chat("第一问");
        assertEquals("你是语音助手", llm.captured.get(0).get("system"));
        assertFalse(llm.captured.get(0).containsKey("messages"));

        List<TelaFatiEvent> events = FlowCollectors.collectList(session.chatStream("第二问"));
        assertEquals(2, events.size());
        List<Map<String, String>> h = session.history();
        assertEquals(2, h.size(), "超出 1 轮上限只保留最新一轮");
        assertEquals("第二问", h.get(0).get("content"));
        assertEquals("你好呀", h.get(1).get("content"));
        @SuppressWarnings("unchecked")
        List<Map<String, String>> sentMessages =
                (List<Map<String, String>>) llm.captured.get(1).get("messages");
        assertEquals("第一问", sentMessages.get(0).get("content"));
    }

    @Test
    void ttsPipelineSplitsSentencesInOrder() {
        FakeLlm llm = new FakeLlm();
        llm.reply = "第一句。第二句！尾巴";
        List<String> spoken = new ArrayList<>();
        StreamingTtsEngine tts =
                new StreamingTtsEngine() {
                    @Override
                    public Flow.Publisher<byte[]> synthesizeStream(
                            String text, Map<String, Object> options) {
                        spoken.add(text);
                        return FlowPublishers.of(text.getBytes());
                    }

                    @Override
                    public String name() {
                        return "fake-tts";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };
        TelaFatiPipeline pipeline = new TelaFatiPipeline(llm, tts);
        List<byte[]> audio = FlowCollectors.collectList(pipeline.speak("hi"));
        assertEquals(List.of("第一句。", "第二句！", "尾巴"), spoken);
        assertEquals(spoken.size(), audio.size());
    }

    @Test
    void speakEventsForwardsToolCallsAndChatSessionExtraOptionsWorks() {
        // 自定义流让事件流带 ToolCallEvent
        StreamingLlmEngine toolLlm =
                new StreamingLlmEngine() {
                    @Override
                    public Flow.Publisher<TelaFatiEvent> chatStream(
                            String prompt, Map<String, Object> options) {
                        return FlowPublishers.of(
                                new ToolCallEvent("c1", "f", "{}", 0), new LlmDeltaEvent("调用完成。"));
                    }

                    @Override
                    public String name() {
                        return "tool-llm";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };
        List<String> spoken = new ArrayList<>();
        StreamingTtsEngine tts =
                new StreamingTtsEngine() {
                    @Override
                    public Flow.Publisher<byte[]> synthesizeStream(
                            String text, Map<String, Object> options) {
                        spoken.add(text);
                        return FlowPublishers.of(new byte[] {1, 2});
                    }

                    @Override
                    public String name() {
                        return "t";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };
        TelaFatiPipeline pipeline = new TelaFatiPipeline(toolLlm, tts);
        List<ToolCallEvent> tools = new ArrayList<>();
        List<byte[]> audio =
                FlowCollectors.collectList(
                        pipeline.speakEvents(
                                toolLlm.chatStream("hi", Map.of()),
                                Map.of(),
                                e -> {
                                    if (e instanceof ToolCallEvent tc) tools.add(tc);
                                }));
        assertEquals(1, tools.size());
        assertEquals("f", tools.get(0).name());
        assertEquals(List.of("调用完成。"), spoken);
        assertEquals(1, audio.size());

        // ChatSession.chatStream(text, extraOptions) 合并 tools 并记录历史
        FakeLlm base = new FakeLlm();
        ChatSession cs = new ChatSession(base, "sys", 5);
        FlowCollectors.collectList(
                cs.chatStream("带工具提问", Map.of("tools", List.of(Map.of("type", "function")))));
        assertEquals("带工具提问", cs.history().get(0).get("content"));
        assertNotNull(base.captured.get(0).get("tools"));
        assertEquals("sys", base.captured.get(0).get("system"));

        // userText=null 时只透传不自动写历史
        FlowCollectors.collectList(cs.chatStream(null, Map.of("tools", List.of())));
        assertEquals(2, cs.history().size(), "userText=null 的工具续轮不应额外写入 user/assistant 历史");
    }

    @Test
    void emotionAndSessionGuardBehave() {
        EmotionResolver r = EmotionResolver.keywordHeuristic();
        assertEquals("happy", r.resolve("哈哈太好了"));
        assertEquals("sad", r.resolve("好难过"));
        assertEquals("neutral", r.resolve("今天天气如何"));
        assertEquals("neutral", r.resolve(null));

        EngineSessionGuard guard = new EngineSessionGuard(1);
        assertTrue(guard.tryAcquire());
        assertFalse(guard.tryAcquire());
        guard.release();
        assertTrue(guard.tryAcquire());
    }
}
