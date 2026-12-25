package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.asr.StreamingAsrSession;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import io.github.lincanyitse.telafati.json.Json;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StreamingAsrSessionTest {

    private static final String FAKE_KEY = "sk-test-fake-key-ws-987";
    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static SpeechSegment seg(int seed, int samples) {
        byte[] pcm = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            pcm[i * 2] = (byte) ((i + seed) & 0xFF);
            pcm[i * 2 + 1] = (byte) ((seed * 3 + i / 4) & 0xFF);
        }
        return new SpeechSegment(pcm, 16000, 0, samples / 16);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static void sendDuplexEvent(
            MiniWsServer.Connection conn, String taskId, String event, Object payload)
            throws IOException {
        Map<String, Object> header = new ConcurrentHashMap<>();
        header.put("task_id", taskId);
        header.put("event", event);
        Map<String, Object> m = new ConcurrentHashMap<>();
        m.put("header", header);
        m.put("payload", payload);
        conn.sendText(Json.stringify(m));
    }

    private static List<String> describeEvents(List<TranscriptEvent> events) {
        synchronized (events) {
            return events.stream().map(e -> (e.isPartial() ? "P:" : "F:") + e.text()).toList();
        }
    }

    @Test
    void paraformerSessionReusesSingleWebSocketAndSerializesTasks() throws Exception {
        SpeechSegment a1 = seg(1, 1600);
        SpeechSegment a2 = seg(2, 1600);
        SpeechSegment b = seg(3, 3200);
        SpeechSegment c = seg(4, 2400);

        AtomicInteger handshakes = new AtomicInteger();
        List<String> runTaskIds = Collections.synchronizedList(new ArrayList<>());
        List<String> finishTaskIds = Collections.synchronizedList(new ArrayList<>());
        Map<String, Integer> turnNoByTask = new ConcurrentHashMap<>();
        Map<String, byte[]> pcmByTask = new ConcurrentHashMap<>();
        Map<String, Boolean> inputPresent = new ConcurrentHashMap<>();
        AtomicBoolean taskActive = new AtomicBoolean(false);
        AtomicBoolean overlapDetected = new AtomicBoolean(false);
        AtomicBoolean muteNextFinish = new AtomicBoolean(false);
        CountDownLatch fourthFinishSeen = new CountDownLatch(1);
        CountDownLatch serverClosed = new CountDownLatch(1);

        try (MiniWsServer server =
                        new MiniWsServer(
                                new MiniWsServer.Listener() {
                                    @Override
                                    public void onOpen(MiniWsServer.Connection conn) {
                                        handshakes.incrementAndGet();
                                        conn.attrs.put("pcm", new ByteArrayOutputStream());
                                    }

                                    @Override
                                    public void onBinary(
                                            MiniWsServer.Connection conn, byte[] data) {
                                        ((ByteArrayOutputStream) conn.attrs.get("pcm"))
                                                .writeBytes(data);
                                    }

                                    @Override
                                    public void onText(MiniWsServer.Connection conn, String text) {
                                        try {
                                            Map<String, Object> json = Json.parseObject(text);
                                            String action =
                                                    Json.strAt(json, "", "header", "action");
                                            String taskId =
                                                    Json.strAt(json, null, "header", "task_id");
                                            if ("run-task".equals(action)) {
                                                if (!taskActive.compareAndSet(false, true)) {
                                                    overlapDetected.set(true);
                                                }
                                                int turnNo = runTaskIds.size() + 1;
                                                runTaskIds.add(taskId);
                                                turnNoByTask.put(taskId, turnNo);
                                                inputPresent.put(
                                                        taskId,
                                                        Json.asObject(json.get("payload")) != null
                                                                && Json.asObject(
                                                                                        json.get(
                                                                                                "payload"))
                                                                                .get("input")
                                                                        instanceof Map);
                                                sendDuplexEvent(
                                                        conn, taskId, "task-started", Map.of());
                                            } else if ("finish-task".equals(action)) {
                                                finishTaskIds.add(taskId);
                                                pcmByTask.put(
                                                        taskId,
                                                        ((ByteArrayOutputStream)
                                                                        conn.attrs.get("pcm"))
                                                                .toByteArray());
                                                ((ByteArrayOutputStream) conn.attrs.get("pcm"))
                                                        .reset();
                                                if (muteNextFinish.getAndSet(false)) {
                                                    fourthFinishSeen.countDown();
                                                    return;
                                                }
                                                int turnNo = turnNoByTask.get(taskId);
                                                String partial =
                                                        "{\"output\":{\"sentence\":{\"text\":\"半句"
                                                                + turnNo
                                                                + "\",\"sentence_end\":false}}}";
                                                sendDuplexEvent(
                                                        conn,
                                                        taskId,
                                                        "result-generated",
                                                        Json.parseObject(partial));
                                                if (turnNo != 3) {
                                                    // 第 3 轮故意只发 partial 不发 sentence_end=true，验证会话兜底
                                                    // final
                                                    String fin =
                                                            "{\"output\":{\"sentence\":{\"text\":\"第"
                                                                    + turnNo
                                                                    + "句定稿\",\"sentence_end\":true}}}";
                                                    sendDuplexEvent(
                                                            conn,
                                                            taskId,
                                                            "result-generated",
                                                            Json.parseObject(fin));
                                                }
                                                taskActive.set(false);
                                                sendDuplexEvent(
                                                        conn, taskId, "task-finished", Map.of());
                                            }
                                        } catch (IOException e) {
                                            conn.abort();
                                        }
                                    }

                                    @Override
                                    public void onClosed(
                                            MiniWsServer.Connection conn, int code, String reason) {
                                        serverClosed.countDown();
                                    }
                                });
                ParaformerWsAsrEngine engine =
                        new ParaformerWsAsrEngine(
                                server.wsBase(),
                                FAKE_KEY,
                                null,
                                16000,
                                null,
                                false,
                                Map.of(),
                                null,
                                HTTP_CLIENT,
                                5,
                                10)) {
            assertTrue(engine.supportsStreamingSession());
            List<TranscriptEvent> events = Collections.synchronizedList(new ArrayList<>());
            List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

            StreamingAsrSession session = engine.openStreamingSession(events::add, errors::add);
            assertTrue(session.isOpen());

            session.push(a1);
            session.push(a2);
            CompletableFuture<String> f1 = session.endSegment();
            session.push(b);
            CompletableFuture<String> f2 = session.endSegment();
            CompletableFuture<String> f3 = session.pushSegment(c);

            assertEquals("第1句定稿", f1.get(3, TimeUnit.SECONDS));
            assertEquals("第2句定稿", f2.get(3, TimeUnit.SECONDS));
            assertEquals("半句3", f3.get(3, TimeUnit.SECONDS));
            // 空切句（两次 endSegment 之间无非空音频）不发网络帧立即以空串完成
            assertEquals("", session.endSegment().get(1, TimeUnit.SECONDS));

            assertEquals(1, handshakes.get(), "三段音频只能建立一次 WS 握手");
            assertEquals(3, runTaskIds.size(), "两轮 push 合并为第 1 句 + 第 2、3 句，共 3 个 run-task");
            assertEquals(3, runTaskIds.stream().distinct().count(), "每个任务必须使用新的 task_id");
            assertEquals(runTaskIds, finishTaskIds, "finish-task 顺序与 run-task 一一对应");
            assertFalse(overlapDetected.get(), "严禁上一轮未 task-finished 就并发开启下一轮任务");
            assertTrue(inputPresent.values().stream().allMatch(Boolean.TRUE::equals));

            assertArrayEquals(concat(a1.pcm(), a2.pcm()), pcmByTask.get(runTaskIds.get(0)));
            assertArrayEquals(b.pcm(), pcmByTask.get(runTaskIds.get(1)));
            assertArrayEquals(c.pcm(), pcmByTask.get(runTaskIds.get(2)));

            assertEquals(
                    List.of("P:半句1", "F:第1句定稿", "P:半句2", "F:第2句定稿", "P:半句3", "F:半句3"),
                    describeEvents(events));
            assertTrue(errors.isEmpty());

            // 在途未完成轮次：close 立即中止并异常完成 pending future，且不回调 onError，close 幂等
            muteNextFinish.set(true);
            session.push(a1);
            CompletableFuture<String> pending = session.endSegment();
            assertTrue(fourthFinishSeen.await(3, TimeUnit.SECONDS));
            session.close();
            session.close();
            assertFalse(session.isOpen());
            assertThrows(ExecutionException.class, () -> pending.get(1, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> session.push(a1));
            assertTrue(serverClosed.await(3, TimeUnit.SECONDS));
            assertTrue(errors.isEmpty(), "用户主动 close 不应触发 onError");

            engine.close();
        }
    }

    @Test
    void paraformerTaskFailedFailsSessionOnceAndStopsReuse() throws Exception {
        AtomicInteger handshakes = new AtomicInteger();
        CountDownLatch errorLatch = new CountDownLatch(1);
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

        try (MiniWsServer server =
                        new MiniWsServer(
                                new MiniWsServer.Listener() {
                                    @Override
                                    public void onOpen(MiniWsServer.Connection conn) {
                                        handshakes.incrementAndGet();
                                    }

                                    @Override
                                    public void onText(MiniWsServer.Connection conn, String text) {
                                        Map<String, Object> json = Json.parseObject(text);
                                        String action = Json.strAt(json, "", "header", "action");
                                        String taskId = Json.strAt(json, null, "header", "task_id");
                                        try {
                                            if ("run-task".equals(action)) {
                                                sendDuplexEvent(
                                                        conn, taskId, "task-started", Map.of());
                                            } else if ("finish-task".equals(action)) {
                                                conn.sendText(
                                                        "{\"header\":{\"task_id\":\""
                                                                + taskId
                                                                + "\",\"event\":\"task-failed\",\"error_code\":\"BadAudio\",\"error_message\":\"音频损坏\"},\"payload\":{}}");
                                            }
                                        } catch (IOException e) {
                                            conn.abort();
                                        }
                                    }
                                });
                ParaformerWsAsrEngine engine =
                        new ParaformerWsAsrEngine(server.wsBase(), FAKE_KEY, null)) {
            StreamingAsrSession session =
                    engine.openStreamingSession(
                            e -> {},
                            err -> {
                                errors.add(err);
                                errorLatch.countDown();
                            });

            session.push(seg(9, 1600));
            CompletableFuture<String> f = session.endSegment();
            assertThrows(ExecutionException.class, () -> f.get(3, TimeUnit.SECONDS));
            assertTrue(errorLatch.await(3, TimeUnit.SECONDS));
            assertFalse(session.isOpen());
            assertEquals(1, errors.size(), "会话故障只回调一次 onError");
            String msg = String.valueOf(errors.get(0).getMessage());
            assertTrue(msg.contains("BadAudio") || msg.contains("音频损坏"), msg);
            assertFalse(msg.contains(FAKE_KEY));
            assertThrows(IllegalStateException.class, () -> session.push(seg(10, 1600)));
            assertThrows(IllegalStateException.class, session::endSegment);
            assertEquals(1, handshakes.get(), "task-failed 后不得复用坏连接静默重连");
        }
    }

    @Test
    void qwenManualSessionReusesSessionWithCommitsAndOrderedEvents() throws Exception {
        String[] answers = {"第一句", "第二句", "第三句"};
        AtomicInteger handshakes = new AtomicInteger();
        AtomicInteger sessionUpdates = new AtomicInteger();
        AtomicInteger commits = new AtomicInteger();
        AtomicInteger sessionFinishBeforeClose = new AtomicInteger();
        AtomicBoolean turnDetectionExplicitNull = new AtomicBoolean(false);
        Map<Integer, byte[]> committedPcm = new ConcurrentHashMap<>();
        CountDownLatch serverClosed = new CountDownLatch(1);

        try (MiniWsServer server =
                        new MiniWsServer(
                                new MiniWsServer.Listener() {
                                    @Override
                                    public void onOpen(MiniWsServer.Connection conn) {
                                        handshakes.incrementAndGet();
                                        conn.attrs.put("pcm", new ByteArrayOutputStream());
                                    }

                                    @Override
                                    public void onText(MiniWsServer.Connection conn, String text) {
                                        try {
                                            Map<String, Object> json = Json.parseObject(text);
                                            String type = Json.str(json.get("type"), "");
                                            if ("session.update".equals(type)) {
                                                sessionUpdates.incrementAndGet();
                                                Map<String, Object> sess =
                                                        Json.asObject(json.get("session"));
                                                turnDetectionExplicitNull.set(
                                                        sess != null
                                                                && sess.containsKey(
                                                                        "turn_detection")
                                                                && sess.get("turn_detection")
                                                                        == null);
                                                sendEvent(conn, "session.updated", Map.of());
                                            } else if ("input_audio_buffer.append".equals(type)) {
                                                String audio = Json.str(json.get("audio"), "");
                                                byte[] decoded = Base64.getDecoder().decode(audio);
                                                ((ByteArrayOutputStream) conn.attrs.get("pcm"))
                                                        .writeBytes(decoded);
                                            } else if ("input_audio_buffer.commit".equals(type)) {
                                                int idx = commits.incrementAndGet();
                                                committedPcm.put(
                                                        idx,
                                                        ((ByteArrayOutputStream)
                                                                        conn.attrs.get("pcm"))
                                                                .toByteArray());
                                                ((ByteArrayOutputStream) conn.attrs.get("pcm"))
                                                        .reset();
                                                sendEvent(
                                                        conn,
                                                        "conversation.item.input_audio_transcription.text",
                                                        Map.of(
                                                                "text",
                                                                "部分",
                                                                "stash",
                                                                String.valueOf(idx)));
                                                sendEvent(
                                                        conn,
                                                        "conversation.item.input_audio_transcription.completed",
                                                        Map.of("transcript", answers[idx - 1]));
                                            } else if ("session.finish".equals(type)) {
                                                sessionFinishBeforeClose.incrementAndGet();
                                                sendEvent(conn, "session.finished", Map.of());
                                            }
                                        } catch (IOException e) {
                                            conn.abort();
                                        }
                                    }

                                    @Override
                                    public void onClosed(
                                            MiniWsServer.Connection conn, int code, String reason) {
                                        serverClosed.countDown();
                                    }
                                });
                QwenRealtimeAsrEngine engine =
                        new QwenRealtimeAsrEngine(
                                server.wsBase(),
                                FAKE_KEY,
                                null,
                                16000,
                                null,
                                null,
                                "manual",
                                0.2,
                                800,
                                null,
                                Map.of(),
                                HTTP_CLIENT,
                                5,
                                10)) {
            assertTrue(engine.supportsStreamingSession());
            List<TranscriptEvent> events = Collections.synchronizedList(new ArrayList<>());
            List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

            SpeechSegment a1 = seg(11, 1600);
            SpeechSegment a2 = seg(12, 1600);
            SpeechSegment b = seg(13, 2400);
            SpeechSegment c = seg(14, 1600);

            try (StreamingAsrSession session =
                    engine.openStreamingSession(events::add, errors::add)) {
                session.push(a1);
                session.push(a2);
                CompletableFuture<String> f1 = session.endSegment();
                assertEquals("第一句", f1.get(3, TimeUnit.SECONDS), "future 返回时该句定稿已就绪");
                // future 完成时必须已经完成该句 final 回调
                assertTrue(describeEvents(events).contains("F:第一句"));

                CompletableFuture<String> f2 = session.pushSegment(b);
                assertEquals("第二句", f2.get(3, TimeUnit.SECONDS));

                session.push(c);
                assertEquals("第三句", session.endSegment().get(3, TimeUnit.SECONDS));
                assertEquals("", session.endSegment().get(1, TimeUnit.SECONDS));

                assertEquals(1, handshakes.get(), "多段识别只建立一次 WS 连接");
                assertEquals(1, sessionUpdates.get(), "同一 session 只发一次 session.update");
                assertTrue(
                        turnDetectionExplicitNull.get(),
                        "manual 模式 session.update 应发 turn_detection=null");
                assertEquals(3, commits.get(), "manual 模式每句一次 commit，空切句不发 commit");
                assertEquals(0, sessionFinishBeforeClose.get(), "多轮期间不得提前发 session.finish");
                assertArrayEquals(concat(a1.pcm(), a2.pcm()), committedPcm.get(1));
                assertArrayEquals(b.pcm(), committedPcm.get(2));
                assertArrayEquals(c.pcm(), committedPcm.get(3));
                assertEquals(
                        List.of("P:部分1", "F:第一句", "P:部分2", "F:第二句", "P:部分3", "F:第三句"),
                        describeEvents(events));
                assertTrue(errors.isEmpty());
            }

            assertTrue(serverClosed.await(3, TimeUnit.SECONDS), "close 后底层 WS 必须释放");
        }
    }

    @Test
    void qwenServerVadSessionNeverSendsCommit() throws Exception {
        AtomicBoolean sawCommit = new AtomicBoolean(false);
        AtomicInteger appendFrames = new AtomicInteger();
        List<TranscriptEvent> events = Collections.synchronizedList(new ArrayList<>());

        try (MiniWsServer server =
                        new MiniWsServer(
                                new MiniWsServer.Listener() {
                                    @Override
                                    public void onOpen(MiniWsServer.Connection conn) {}

                                    @Override
                                    public void onText(MiniWsServer.Connection conn, String text) {
                                        try {
                                            Map<String, Object> json = Json.parseObject(text);
                                            String type = Json.str(json.get("type"), "");
                                            if ("session.update".equals(type)) {
                                                sendEvent(conn, "session.updated", Map.of());
                                            } else if ("input_audio_buffer.commit".equals(type)) {
                                                sawCommit.set(true);
                                            } else if ("input_audio_buffer.append".equals(type)) {
                                                int n = appendFrames.incrementAndGet();
                                                // 每句固定 2 个 append 分片：收齐第 2/4 片立即从另一线程发
                                                // .completed（可能早于 worker 进入等待）
                                                if (n == 2 || n == 4) {
                                                    String answer = n == 2 ? "VAD甲" : "VAD乙";
                                                    Thread.ofPlatform()
                                                            .daemon(true)
                                                            .start(() -> {
                                                                try {
                                                                    sendEvent(
                                                                            conn,
                                                                            "conversation.item.input_audio_transcription.completed",
                                                                            Map.of(
                                                                                    "transcript",
                                                                                    answer));
                                                                } catch (IOException e) {
                                                                    conn.abort();
                                                                }
                                                            });
                                                }
                                            }
                                        } catch (IOException e) {
                                            conn.abort();
                                        }
                                    }
                                });
                QwenRealtimeAsrEngine engine =
                        new QwenRealtimeAsrEngine(
                                server.wsBase(),
                                FAKE_KEY,
                                null,
                                16000,
                                null,
                                null,
                                "server_vad",
                                0.2,
                                800,
                                null,
                                Map.of(),
                                HTTP_CLIENT,
                                5,
                                10)) {
            try (StreamingAsrSession session =
                    engine.openStreamingSession(events::add, err -> fail("不应失败: " + err))) {
                // chunkBytes = max(640, 16000*2/10) = 3200 字节，传 6400 字节产生 2 个 append
                session.push(seg(21, 3200));
                assertEquals("VAD甲", session.endSegment().get(3, TimeUnit.SECONDS));
                session.push(seg(22, 3200));
                assertEquals("VAD乙", session.endSegment().get(3, TimeUnit.SECONDS));
                assertFalse(sawCommit.get(), "server_vad 模式协议禁止发送 commit");
                assertEquals(List.of("F:VAD甲", "F:VAD乙"), describeEvents(events));
            }
        }
    }

    @Test
    void engineCloseClosesOpenStreamingSessions() throws Exception {
        try (MiniWsServer server =
                new MiniWsServer(
                        new MiniWsServer.Listener() {
                            @Override
                            public void onOpen(MiniWsServer.Connection conn) {}

                            @Override
                            public void onText(MiniWsServer.Connection conn, String text) {
                                try {
                                    String action =
                                            Json.strAt(
                                                    Json.parseObject(text), "", "header", "action");
                                    String taskId =
                                            Json.strAt(
                                                    Json.parseObject(text),
                                                    null,
                                                    "header",
                                                    "task_id");
                                    if ("run-task".equals(action)) {
                                        sendDuplexEvent(conn, taskId, "task-started", Map.of());
                                    }
                                } catch (IOException e) {
                                    conn.abort();
                                }
                            }
                        })) {
            ParaformerWsAsrEngine engine =
                    new ParaformerWsAsrEngine(server.wsBase(), FAKE_KEY, null);
            StreamingAsrSession session = engine.openStreamingSession(e -> {});
            assertTrue(session.isOpen());
            engine.close();
            assertFalse(session.isOpen());
            assertThrows(IllegalStateException.class, () -> session.push(seg(1, 1600)));
        }
    }

    private static void sendEvent(MiniWsServer.Connection c, String type, Map<String, Object> extra)
            throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("event_id", "srv-" + System.nanoTime());
        m.putAll(extra);
        c.sendText(Json.stringify(m));
    }
}
