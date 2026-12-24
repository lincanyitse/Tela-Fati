package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.codec.ResampleBackend;
import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.LlmDoneEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.ToolCallEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.starter.realtime.RealtimeWebSocketHandler;
import io.github.lincanyitse.telafati.starter.support.FakeWebSocketSession;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.AdaptiveVadEngine;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;

class RealtimeManualAndToolsIntegrationTest {

    private AdaptiveVadEngine vad;

    @AfterEach
    void closeVad() {
        if (vad != null) vad.close();
    }

    private static final class ScriptedLlm implements StreamingLlmEngine {
        final List<Map<String, Object>> callOptions = new CopyOnWriteArrayList<>();
        final Queue<Flow.Publisher<TelaFatiEvent>> scripts = new ConcurrentLinkedQueue<>();

        @Override
        public Flow.Publisher<TelaFatiEvent> chatStream(
                String prompt, Map<String, Object> options) {
            callOptions.add(options);
            Flow.Publisher<TelaFatiEvent> next = scripts.poll();
            if (next != null) return next;
            return FlowPublishers.of(
                    new LlmDeltaEvent("默认语音回复。"), new LlmDoneEvent("默认语音回复。", "stop"));
        }

        @Override
        public String name() {
            return "scripted-llm";
        }

        @Override
        public boolean isRunning() {
            return true;
        }

        @Override
        public void close() {}
    }

    private static StreamingTtsEngine pcmTts() {
        short[] s = new short[2400]; // 100ms 24kHz 正弦
        for (int i = 0; i < s.length; i++)
            s[i] = (short) (Math.sin(2 * Math.PI * 440 * i / 24000.0) * 12000);
        byte[] pcm = Pcm16.fromShorts(s);
        return new StreamingTtsEngine() {
            @Override
            public Flow.Publisher<byte[]> synthesizeStream(
                    String text, Map<String, Object> options) {
                return FlowPublishers.of(pcm);
            }

            @Override
            public String name() {
                return "pcm-tts";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public int outputSampleRate() {
                return 24000;
            }

            @Override
            public void close() {}
        };
    }

    private RealtimeWebSocketHandler newHandler(ScriptedLlm llm, AsrEngine asr) {
        vad = new AdaptiveVadEngine(16000);
        EngineSessionGuard guard = new EngineSessionGuard(4);
        return new RealtimeWebSocketHandler(
                vad, asr, llm, pcmTts(), null, "tela-fati", guard, ResampleBackend.AUTO);
    }

    @Test
    void manualTurnDetectionCommitAndResponseCreateFlow() throws Exception {
        ScriptedLlm llm = new ScriptedLlm();
        int[] asrRate = {0};
        int[] asrPcmLen = {0};
        AsrEngine asr =
                new AsrEngine() {
                    @Override
                    public String transcribe(SpeechSegment segment) {
                        asrRate[0] = segment.sampleRate();
                        asrPcmLen[0] = segment.pcm().length;
                        return "今天天气怎么样";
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

        RealtimeWebSocketHandler handler = newHandler(llm, asr);
        FakeWebSocketSession client = new FakeWebSocketSession();
        handler.afterConnectionEstablished(client.session);
        List<Map<String, Object>> all = new ArrayList<>();
        try {
            // 切手动 turn_detection（GA audio.input.turn_detection = null）
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"session.update\",\"session\":{\"audio\":{\"input\":{\"turn_detection\":null}}}}");
            awaitUntil(client, all, list -> hasType(list, "session.updated"), 3000);
            Map<String, Object> updated = lastOfType(all, "session.updated");
            assertNotNull(updated);
            assertTrue(Json.asObject(updated.get("session")).containsKey("turn_detection"));

            // append 400ms 24kHz 音频：手动模式下不应自动产生 response.created
            int mark1 = all.size();
            sendPcmAppends(handler, client, sine24k(440, 0.4));
            Thread.sleep(200);
            drainInto(client, all);
            assertFalse(hasType(slice(all, mark1), "response.created"), "手动模式 append 不应自动触发回复");

            // commit：应回 committed + transcription.completed（同 item_id），且仍不回复
            int markCommit = all.size();
            sendJson(handler, client, "{\"type\":\"input_audio_buffer.commit\"}");
            awaitUntil(
                    client,
                    all,
                    l -> hasType(l, "conversation.item.input_audio_transcription.completed"),
                    4000);
            List<Map<String, Object>> commitBatch = slice(all, markCommit);
            Map<String, Object> committed =
                    findFirstOfType(commitBatch, "input_audio_buffer.committed");
            Map<String, Object> comp =
                    findFirstOfType(
                            commitBatch, "conversation.item.input_audio_transcription.completed");
            assertNotNull(committed);
            assertNotNull(comp);
            assertEquals(
                    committed.get("item_id"), comp.get("item_id"), "committed 与转写完成共用同一 item_id");
            assertEquals("今天天气怎么样", comp.get("transcript"));
            assertFalse(hasType(commitBatch, "response.created"), "commit 本身不触发模型回复");
            assertEquals(16000, asrRate[0]);
            assertTrue(asrPcmLen[0] > 2000);
            assertEquals(0, llm.callOptions.size());

            // response.create：触发一轮 LLM+TTS 语音回复，LLM messages 中包含 commit 识别出的用户文本
            int markCreate = all.size();
            sendJson(handler, client, "{\"type\":\"response.create\"}");
            awaitUntil(client, all, l -> hasType(slice(l, markCreate), "response.done"), 5000);
            List<Map<String, Object>> createBatch = slice(all, markCreate);
            assertEquals(1, countType(createBatch, "response.created"));
            assertEquals(1, countType(createBatch, "response.done"));
            assertTrue(countType(createBatch, "response.output_audio.delta") >= 1);
            assertTrue(hasStatusResponseDone(createBatch, "completed"));
            assertEquals(1, llm.callOptions.size());
            List<Object> msgs = Json.asList(llm.callOptions.get(0).get("messages"));
            assertNotNull(msgs);
            assertTrue(
                    msgs.stream().anyMatch(m -> "今天天气怎么样".equals(Json.asObject(m).get("content"))));

            // 第二轮 response.create 上下文应包含上一轮 assistant 文本回复（多轮上下文连续）
            int markSecondCreate = all.size();
            sendJson(handler, client, "{\"type\":\"response.create\"}");
            awaitUntil(
                    client, all, l -> hasType(slice(l, markSecondCreate), "response.done"), 5000);
            assertEquals(2, llm.callOptions.size());
            List<Object> secondMsgs = Json.asList(llm.callOptions.get(1).get("messages"));
            assertNotNull(secondMsgs);
            assertTrue(
                    secondMsgs.stream()
                            .anyMatch(m ->
                                    "assistant".equals(Json.asObject(m).get("role"))
                                            && "默认语音回复。".equals(Json.asObject(m).get("content"))));

            // clear：先 append 再 clear，之后 commit 报空缓冲错误
            sendPcmAppends(handler, client, sine24k(440, 0.1));
            int markClear = all.size();
            sendJson(handler, client, "{\"type\":\"input_audio_buffer.clear\"}");
            awaitUntil(
                    client,
                    all,
                    l -> hasType(slice(l, markClear), "input_audio_buffer.cleared"),
                    3000);
            int markEmptyCommit = all.size();
            sendJson(handler, client, "{\"type\":\"input_audio_buffer.commit\"}");
            awaitUntil(client, all, l -> hasType(slice(l, markEmptyCommit), "error"), 3000);
            assertTrue(hasType(slice(all, markEmptyCommit), "error"));
            assertFalse(hasType(slice(all, markEmptyCommit), "response.created"));
        } finally {
            handler.afterConnectionClosed(client.session, CloseStatus.NORMAL);
        }
    }

    @Test
    void turnDetectionSwitchBackToServerVadRestoresAutoPipeline() throws Exception {
        ScriptedLlm llm = new ScriptedLlm();
        AsrEngine asr = fixedAsr("服务端 VAD 识别文本");
        RealtimeWebSocketHandler handler = newHandler(llm, asr);
        FakeWebSocketSession client = new FakeWebSocketSession();
        handler.afterConnectionEstablished(client.session);
        List<Map<String, Object>> all = new ArrayList<>();
        try {
            // 先切手动再切回 beta turn_detection server_vad
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"session.update\",\"session\":{\"turn_detection\":null}}");
            awaitUntil(client, all, l -> hasType(l, "session.updated"), 3000);
            int mark = all.size();
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"session.update\",\"session\":{\"turn_detection\":{\"type\":\"server_vad\"}}}");
            awaitUntil(client, all, l -> hasType(slice(l, mark), "session.updated"), 3000);

            int markAudio = all.size();
            sendPcmAppends(handler, client, sine24k(440, 0.8));
            sendPcmAppends(handler, client, new byte[24000 * 2]); // 静音触发 VAD 切句
            awaitUntil(client, all, l -> hasType(slice(l, markAudio), "response.done"), 15000);
            List<Map<String, Object>> batch = slice(all, markAudio);
            assertTrue(hasType(batch, "response.created"), "切回 server_vad 后恢复 VAD 自动触发回复");
            assertTrue(
                    hasStatusResponseDone(batch, "completed"),
                    "收到 completed 的 response.done: " + batch);
        } finally {
            handler.afterConnectionClosed(client.session, CloseStatus.NORMAL);
        }
    }

    @Test
    void conversationItemCreateAcksAndResponseCreateEmptyContextError() throws Exception {
        ScriptedLlm llm = new ScriptedLlm();
        RealtimeWebSocketHandler handler = newHandler(llm, fixedAsr(""));
        FakeWebSocketSession client = new FakeWebSocketSession();
        handler.afterConnectionEstablished(client.session);
        List<Map<String, Object>> all = new ArrayList<>();
        try {
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"session.update\",\"session\":{\"turn_detection\":null}}");
            // 无任何上下文时 response.create 直接报 error 而不发 response.created
            int markEmpty = all.size();
            sendJson(handler, client, "{\"type\":\"response.create\"}");
            awaitUntil(client, all, l -> hasType(slice(l, markEmpty), "error"), 3000);
            assertFalse(hasType(slice(all, markEmpty), "response.created"));

            // conversation.item.create 文本项 -> added + done
            int markItem = all.size();
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"conversation.item.create\",\"item\":{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"手动文字提问\"}]}}");
            awaitUntil(
                    client, all, l -> hasType(slice(l, markItem), "conversation.item.done"), 3000);
            List<Map<String, Object>> itemBatch = slice(all, markItem);
            Map<String, Object> added = findFirstOfType(itemBatch, "conversation.item.added");
            Map<String, Object> done = findFirstOfType(itemBatch, "conversation.item.done");
            assertNotNull(added);
            assertNotNull(done);
            assertEquals(
                    Json.asObject(added.get("item")).get("id"),
                    Json.asObject(done.get("item")).get("id"));
            assertEquals("realtime.item", Json.asObject(done.get("item")).get("object"));
            assertEquals("completed", Json.asObject(done.get("item")).get("status"));

            // response.create 引用上下文中的 user 文本
            sendJson(handler, client, "{\"type\":\"response.create\"}");
            int beforeDoneCount = countType(all, "response.done");
            awaitUntil(client, all, l -> countType(l, "response.done") > beforeDoneCount, 4000);
            assertEquals(1, llm.callOptions.size());
            List<Object> msgs = Json.asList(llm.callOptions.get(0).get("messages"));
            assertTrue(
                    msgs.stream().anyMatch(m -> "手动文字提问".equals(Json.asObject(m).get("content"))));
        } finally {
            handler.afterConnectionClosed(client.session, CloseStatus.NORMAL);
        }
    }

    @Test
    void responseCancelCascadesLlmCancelAndEmitsDoneExactlyOnce() throws Exception {
        ScriptedLlm llm = new ScriptedLlm();
        RealtimeWebSocketHandler handler = newHandler(llm, fixedAsr(""));
        FakeWebSocketSession client = new FakeWebSocketSession();
        handler.afterConnectionEstablished(client.session);
        List<Map<String, Object>> all = new ArrayList<>();
        AtomicBoolean llmCancelled = new AtomicBoolean(false);

        llm.scripts.add(subscriber ->
                subscriber.onSubscribe(
                        new Flow.Subscription() {
                            final AtomicBoolean cancelled = new AtomicBoolean(false);

                            @Override
                            public void request(long n) {
                                Thread.ofPlatform()
                                        .daemon()
                                        .start(() -> {
                                            try {
                                                subscriber.onNext(new LlmDeltaEvent("先播第一句话。"));
                                                for (int i = 0; i < 40 && !cancelled.get(); i++) {
                                                    Thread.sleep(50);
                                                    if (cancelled.get()) break;
                                                    subscriber.onNext(new LlmDeltaEvent("后续未说完的话"));
                                                }
                                                if (!cancelled.get()) {
                                                    subscriber.onComplete();
                                                }
                                            } catch (Exception ignored) {
                                                // 测试桩模拟流异常中断忽略
                                            }
                                        });
                            }

                            @Override
                            public void cancel() {
                                cancelled.set(true);
                                llmCancelled.set(true);
                            }
                        }));

        try {
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"session.update\",\"session\":{\"turn_detection\":null}}");
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"conversation.item.create\",\"item\":{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"讲一个长故事\"}]}}");
            awaitUntil(client, all, l -> hasType(l, "conversation.item.done"), 3000);

            int mark = all.size();
            sendJson(handler, client, "{\"type\":\"response.create\"}");
            awaitUntil(
                    client, all, l -> hasType(slice(l, mark), "response.output_audio.delta"), 4000);
            sendJson(handler, client, "{\"type\":\"response.cancel\"}");
            awaitUntil(client, all, l -> hasType(slice(l, mark), "response.done"), 3000);
            Thread.sleep(250);
            drainInto(client, all);

            List<Map<String, Object>> batch = slice(all, mark);
            List<Map<String, Object>> responseDones = new ArrayList<>();
            for (Map<String, Object> m : batch) {
                if ("response.done".equals(m.get("type"))) responseDones.add(m);
            }
            assertEquals(
                    1,
                    responseDones.size(),
                    "response.cancel 后同一回答严格只收到一次 response.done: " + responseDones);
            assertEquals(
                    "cancelled", Json.asObject(responseDones.get(0).get("response")).get("status"));
            assertTrue(llmCancelled.get(), "response.cancel 级联取消底层 LLM 订阅");
        } finally {
            handler.afterConnectionClosed(client.session, CloseStatus.NORMAL);
        }
    }

    @Test
    void functionCallingEndToEndEventLoopAndToolResultContinuation() throws Exception {
        ScriptedLlm llm = new ScriptedLlm();
        RealtimeWebSocketHandler handler = newHandler(llm, fixedAsr(""));
        FakeWebSocketSession client = new FakeWebSocketSession();
        handler.afterConnectionEstablished(client.session);
        List<Map<String, Object>> all = new ArrayList<>();
        try {
            String sessionUpdate =
                    "{\"type\":\"session.update\",\"session\":{"
                            + "\"instructions\":\"你是语音助手\",\"turn_detection\":null,"
                            + "\"tools\":[{\"type\":\"function\",\"name\":\"get_weather\",\"description\":\"查询天气\",\"parameters\":{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}}],"
                            + "\"tool_choice\":{\"type\":\"function\",\"name\":\"get_weather\"}}}";
            sendJson(handler, client, sessionUpdate);
            awaitUntil(client, all, l -> hasType(l, "session.updated"), 3000);

            llm.scripts.add(
                    FlowPublishers.of(
                            new ToolCallEvent("call_w1", "get_weather", "{\"city\":\"北京\"}", 0),
                            new LlmDoneEvent("", "tool_calls")));
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"conversation.item.create\",\"item\":{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"北京天气怎么样\"}]}}");
            awaitUntil(client, all, l -> hasType(l, "conversation.item.done"), 3000);

            int markTool = all.size();
            sendJson(handler, client, "{\"type\":\"response.create\"}");
            awaitUntil(client, all, l -> hasType(slice(l, markTool), "response.done"), 5000);
            List<Map<String, Object>> toolBatch = slice(all, markTool);

            List<String> expectedOrder =
                    List.of(
                            "response.created",
                            "response.output_item.added",
                            "response.function_call_arguments.delta",
                            "response.function_call_arguments.done",
                            "response.output_item.done",
                            "response.done");
            int prevIdx = -1;
            for (String type : expectedOrder) {
                int idx = indexOfType(toolBatch, type);
                assertTrue(
                        idx > prevIdx,
                        "事件 " + type + " 应按序出现在前序事件之后（实际序列：" + typesOf(toolBatch) + "）");
                prevIdx = idx;
            }

            Map<String, Object> argDone =
                    findFirstOfType(toolBatch, "response.function_call_arguments.done");
            assertEquals("call_w1", argDone.get("call_id"));
            assertEquals("get_weather", argDone.get("name"));
            assertEquals("{\"city\":\"北京\"}", argDone.get("arguments"));
            Map<String, Object> rDone = (Map<String, Object>) toolBatch.get(toolBatch.size() - 1);
            assertNotNull(rDone);
            Map<String, Object> respObj = Json.asObject(rDone.get("response"));
            assertEquals("completed", respObj.get("status"));
            List<Object> outputItems = Json.asList(respObj.get("output"));
            assertNotNull(outputItems);
            assertEquals(1, outputItems.size());
            assertEquals("function_call", Json.asObject(outputItems.get(0)).get("type"));

            // 校验发给 LLM 的 tools/tool_choice 已从 Realtime 扁平格式转成 Chat Completions 嵌套格式
            Map<String, Object> firstCall = llm.callOptions.get(0);
            List<Object> chatTools = Json.asList(firstCall.get("tools"));
            assertNotNull(chatTools);
            Map<String, Object> firstTool = Json.asObject(chatTools.get(0));
            assertNotNull(
                    Json.asObject(firstTool.get("function")), "options.tools 应为嵌套 function 结构");
            assertEquals("get_weather", Json.asObject(firstTool.get("function")).get("name"));
            assertEquals(
                    "get_weather",
                    Json.asObject(Json.asObject(firstCall.get("tool_choice")).get("function"))
                            .get("name"));

            // 客户端执行完函数后回 function_call_output + response.create（并覆盖 response.tool_choice 与
            // instructions）
            int markOut = all.size();
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"conversation.item.create\",\"item\":{\"type\":\"function_call_output\",\"call_id\":\"call_w1\",\"output\":\"{\\\"temp\\\":26}\"}}");
            awaitUntil(
                    client, all, l -> hasType(slice(l, markOut), "conversation.item.done"), 3000);

            llm.scripts.add(
                    FlowPublishers.of(
                            new LlmDeltaEvent("北京今天二十六度。"), new LlmDoneEvent("北京今天二十六度。", "stop")));
            int markTurn2 = all.size();
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"response.create\",\"response\":{\"instructions\":\"一句话回答\",\"tool_choice\":\"none\"}}");
            awaitUntil(client, all, l -> hasType(slice(l, markTurn2), "response.done"), 5000);
            List<Map<String, Object>> turn2 = slice(all, markTurn2);
            assertTrue(hasType(turn2, "response.output_audio.delta"));
            assertFalse(hasType(turn2, "response.function_call_arguments.done"));

            Map<String, Object> secondCall = llm.callOptions.get(1);
            assertEquals("一句话回答", secondCall.get("system"));
            assertEquals("none", secondCall.get("tool_choice"));
            List<Object> msgs2 = Json.asList(secondCall.get("messages"));
            Map<String, Object> lastMsg = Json.asObject(msgs2.get(msgs2.size() - 1));
            assertEquals("tool", lastMsg.get("role"));
            assertEquals("call_w1", lastMsg.get("tool_call_id"));
            assertTrue(String.valueOf(lastMsg.get("content")).contains("26"));
        } finally {
            handler.afterConnectionClosed(client.session, CloseStatus.NORMAL);
        }
    }

    @Test
    void commitConsumesManualBufferAndClearIsSerializedWithCommit() throws Exception {
        ScriptedLlm llm = new ScriptedLlm();
        int asrCalls = 0;
        List<Integer> seenLengths = new CopyOnWriteArrayList<>();
        AsrEngine asr =
                new AsrEngine() {
                    @Override
                    public String transcribe(SpeechSegment segment) {
                        seenLengths.add(segment.pcm().length);
                        return "第一段";
                    }

                    @Override
                    public String name() {
                        return "len-asr";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };
        RealtimeWebSocketHandler handler = newHandler(llm, asr);
        FakeWebSocketSession client = new FakeWebSocketSession();
        handler.afterConnectionEstablished(client.session);
        List<Map<String, Object>> all = new ArrayList<>();
        try {
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"session.update\",\"session\":{\"turn_detection\":null}}");
            awaitUntil(client, all, list -> hasType(list, "session.updated"), 3000);

            // 第一次 commit 应消费并清空缓冲：再次 commit 必须报空缓冲而不是重复识别同一段音频
            sendPcmAppends(handler, client, sine24k(440, 0.3));
            int markFirst = all.size();
            sendJson(handler, client, "{\"type\":\"input_audio_buffer.commit\"}");
            awaitUntil(
                    client,
                    all,
                    l ->
                            hasType(
                                    slice(l, markFirst),
                                    "conversation.item.input_audio_transcription.completed"),
                    4000);
            int markSecond = all.size();
            sendJson(handler, client, "{\"type\":\"input_audio_buffer.commit\"}");
            awaitUntil(
                    client,
                    all,
                    l ->
                            hasType(slice(l, markSecond), "error")
                                    || hasType(
                                            slice(l, markSecond), "input_audio_buffer.committed"),
                    3000);
            assertTrue(
                    hasType(slice(all, markSecond), "error"),
                    "首次 commit 后缓冲应已清空，再次 commit 应报空缓冲: " + slice(all, markSecond));
            assertFalse(hasType(slice(all, markSecond), "input_audio_buffer.committed"));
            assertEquals(1, seenLengths.size(), "不应重复识别同一段缓冲");

            // clear 与紧随其后的 commit 在串行队列中按序执行：先 clear 再 commit 应报空
            sendPcmAppends(handler, client, sine24k(440, 0.2));
            int markClearCommit = all.size();
            sendJson(handler, client, "{\"type\":\"input_audio_buffer.clear\"}");
            sendJson(handler, client, "{\"type\":\"input_audio_buffer.commit\"}");
            awaitUntil(client, all, l -> hasType(slice(l, markClearCommit), "error"), 3000);
            List<Map<String, Object>> batch = slice(all, markClearCommit);
            int idxCleared = indexOfType(batch, "input_audio_buffer.cleared");
            assertTrue(idxCleared >= 0, "收到 input_audio_buffer.cleared");
            assertTrue(hasType(batch, "error"), "clear 后紧接着的 commit 应报空缓冲");
            assertFalse(hasType(batch, "input_audio_buffer.committed"));
        } finally {
            handler.afterConnectionClosed(client.session, CloseStatus.NORMAL);
        }
    }

    @Test
    void clearDoesNotWipeAudioAppendedAfterClear() throws Exception {
        ScriptedLlm llm = new ScriptedLlm();
        List<Integer> seenLengths = new CopyOnWriteArrayList<>();
        AsrEngine asr =
                new AsrEngine() {
                    @Override
                    public String transcribe(SpeechSegment segment) {
                        seenLengths.add(segment.pcm().length);
                        return "后段";
                    }

                    @Override
                    public String name() {
                        return "len-asr";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };
        RealtimeWebSocketHandler handler = newHandler(llm, asr);
        FakeWebSocketSession client = new FakeWebSocketSession();
        handler.afterConnectionEstablished(client.session);
        List<Map<String, Object>> all = new ArrayList<>();
        try {
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"session.update\",\"session\":{\"turn_detection\":null}}");
            awaitUntil(client, all, list -> hasType(list, "session.updated"), 3000);

            byte[] beforeClear = sine24k(440, 0.45);
            byte[] afterClear = sine24k(880, 0.12);

            // append(A) -> clear -> append(B) -> commit：clear 只清 A，不得误删排在它后面的 B
            sendPcmAppends(handler, client, beforeClear);
            int mark = all.size();
            sendJson(handler, client, "{\"type\":\"input_audio_buffer.clear\"}");
            sendPcmAppends(handler, client, afterClear);
            sendJson(handler, client, "{\"type\":\"input_audio_buffer.commit\"}");
            awaitUntil(
                    client,
                    all,
                    l ->
                            hasType(
                                    slice(l, mark),
                                    "conversation.item.input_audio_transcription.completed"),
                    4000);
            List<Map<String, Object>> batch = slice(all, mark);
            assertTrue(hasType(batch, "input_audio_buffer.cleared"), typesOf(batch));
            assertTrue(hasType(batch, "input_audio_buffer.committed"), typesOf(batch));
            assertFalse(hasType(batch, "error"), "clear 后追加的音频应可正常 commit: " + typesOf(batch));
            assertEquals(1, seenLengths.size());
            int committedLen = seenLengths.get(0);
            int expectedAfterBytes = 16000 * 2 * 120 / 1000;
            assertTrue(
                    committedLen >= expectedAfterBytes / 2
                            && committedLen <= expectedAfterBytes + 1024,
                    "commit 的应只包含 clear 之后的 0.12s 音频（clear 前 0.45s 不应混入）：expected~"
                            + expectedAfterBytes
                            + " actual="
                            + committedLen);
        } finally {
            handler.afterConnectionClosed(client.session, CloseStatus.NORMAL);
        }
    }

    @Test
    void llmFailureDuringResponseCreateDoesNotWedgeResponseChannel() throws Exception {
        ScriptedLlm llm = new ScriptedLlm();
        RealtimeWebSocketHandler handler = newHandler(llm, fixedAsr(""));
        FakeWebSocketSession client = new FakeWebSocketSession();
        handler.afterConnectionEstablished(client.session);
        List<Map<String, Object>> all = new ArrayList<>();
        try {
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"session.update\",\"session\":{\"turn_detection\":null}}");
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"conversation.item.create\",\"item\":{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"你好\"}]}}");
            awaitUntil(client, all, l -> hasType(l, "conversation.item.done"), 3000);

            // 第一轮 LLM 同步抛异常（模拟不支持 prompt=null 的引擎）：不得卡死，应回 failed response.done
            llm.scripts.add(subscriber -> {
                throw new IllegalStateException("prompt 不能为 null");
            });
            int markFail = all.size();
            sendJson(handler, client, "{\"type\":\"response.create\"}");
            awaitUntil(client, all, l -> hasType(slice(l, markFail), "response.done"), 4000);
            List<Map<String, Object>> failBatch = slice(all, markFail);
            assertTrue(
                    hasStatusResponseDone(failBatch, "failed"),
                    "LLM 启动失败应发送 failed response.done: " + failBatch);

            // 失败后通道仍可用：下一轮正常完成
            llm.scripts.add(
                    FlowPublishers.of(
                            new LlmDeltaEvent("正常恢复。"), new LlmDoneEvent("正常恢复。", "stop")));
            int markOk = all.size();
            sendJson(handler, client, "{\"type\":\"response.create\"}");
            awaitUntil(client, all, l -> hasType(slice(l, markOk), "response.done"), 4000);
            assertTrue(hasStatusResponseDone(slice(all, markOk), "completed"));
        } finally {
            handler.afterConnectionClosed(client.session, CloseStatus.NORMAL);
        }
    }

    @Test
    void conversationItemCreateSystemRoleIsInjectedIntoSystemInstructions() throws Exception {
        ScriptedLlm llm = new ScriptedLlm();
        RealtimeWebSocketHandler handler = newHandler(llm, fixedAsr(""));
        FakeWebSocketSession client = new FakeWebSocketSession();
        handler.afterConnectionEstablished(client.session);
        List<Map<String, Object>> all = new ArrayList<>();
        try {
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"session.update\",\"session\":{\"turn_detection\":null}}");
            int mark = all.size();
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"conversation.item.create\",\"item\":{\"type\":\"message\",\"role\":\"system\",\"content\":[{\"type\":\"input_text\",\"text\":\"Always reply in French\"}]}}");
            awaitUntil(client, all, l -> hasType(slice(l, mark), "conversation.item.done"), 3000);
            sendJson(handler, client, "{\"type\":\"response.create\"}");
            // 无 user 上下文但 system 消息不算 input，故 应报 no_input；再用 user 消息验证 system 已注入
            awaitUntil(client, all, l -> hasType(slice(l, mark), "error"), 3000);
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"conversation.item.create\",\"item\":{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"hi\"}]}}");
            awaitUntil(client, all, l -> hasType(slice(l, mark), "conversation.item.done"), 3000);
            int mark2 = all.size();
            sendJson(handler, client, "{\"type\":\"response.create\"}");
            awaitUntil(client, all, l -> hasType(slice(l, mark2), "response.done"), 4000);
            Map<String, Object> call = llm.callOptions.get(0);
            assertEquals("Always reply in French", call.get("system"));
        } finally {
            handler.afterConnectionClosed(client.session, CloseStatus.NORMAL);
        }
    }

    // ---------------- 工具方法 ----------------

    private static AsrEngine fixedAsr(String text) {
        return new AsrEngine() {
            @Override
            public String transcribe(SpeechSegment segment) {
                return text;
            }

            @Override
            public String name() {
                return "fixed-asr";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    private static byte[] sine24k(double hz, double seconds) {
        int n = (int) (24000 * seconds);
        short[] s = new short[n];
        for (int i = 0; i < n; i++)
            s[i] = (short) (Math.sin(2 * Math.PI * hz * i / 24000.0) * 14000);
        return Pcm16.fromShorts(s);
    }

    private static void sendJson(
            RealtimeWebSocketHandler handler, FakeWebSocketSession client, String json) {
        try {
            handler.handleMessage(client.session, new TextMessage(json));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void sendPcmAppends(
            RealtimeWebSocketHandler handler, FakeWebSocketSession client, byte[] pcm)
            throws Exception {
        int step = 960;
        for (int off = 0; off < pcm.length; off += step) {
            int end = Math.min(pcm.length, off + step);
            String b64 = Base64.getEncoder().encodeToString(Arrays.copyOfRange(pcm, off, end));
            sendJson(
                    handler,
                    client,
                    "{\"type\":\"input_audio_buffer.append\",\"audio\":\"" + b64 + "\"}");
        }
    }

    private static void drainInto(FakeWebSocketSession client, List<Map<String, Object>> all) {
        WebSocketMessage<?> msg;
        while ((msg = client.sent.poll()) != null) {
            if (msg instanceof TextMessage tm) all.add(Json.parseObject(tm.getPayload()));
        }
    }

    private static void awaitUntil(
            FakeWebSocketSession client,
            List<Map<String, Object>> all,
            Predicate<List<Map<String, Object>>> condition,
            long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            WebSocketMessage<?> msg = client.sent.poll(50, TimeUnit.MILLISECONDS);
            if (msg instanceof TextMessage tm) all.add(Json.parseObject(tm.getPayload()));
            if (condition.test(all)) return;
        }
    }

    private static List<Map<String, Object>> slice(List<Map<String, Object>> all, int from) {
        if (from >= all.size()) return List.of();
        return new ArrayList<>(all.subList(from, all.size()));
    }

    private static boolean hasType(List<Map<String, Object>> list, String type) {
        return list.stream().anyMatch(m -> type.equals(m.get("type")));
    }

    private static boolean hasStatusResponseDone(List<Map<String, Object>> list, String status) {
        return list.stream()
                .anyMatch(m ->
                        "response.done".equals(m.get("type"))
                                && status.equals(Json.asObject(m.get("response")).get("status")));
    }

    private static int countType(List<Map<String, Object>> list, String type) {
        int c = 0;
        for (Map<String, Object> m : list) if (type.equals(m.get("type"))) c++;
        return c;
    }

    private static int indexOfType(List<Map<String, Object>> list, String type) {
        for (int i = 0; i < list.size(); i++) if (type.equals(list.get(i).get("type"))) return i;
        return -1;
    }

    private static Map<String, Object> findFirstOfType(
            List<Map<String, Object>> list, String type) {
        for (Map<String, Object> m : list) if (type.equals(m.get("type"))) return m;
        return null;
    }

    private static Map<String, Object> lastOfType(List<Map<String, Object>> list, String type) {
        for (int i = list.size() - 1; i >= 0; i--)
            if (type.equals(list.get(i).get("type"))) return list.get(i);
        return null;
    }

    private static String typesOf(List<Map<String, Object>> list) {
        List<String> t = new ArrayList<>();
        for (Map<String, Object> m : list) t.add(String.valueOf(m.get("type")));
        return t.toString();
    }
}
