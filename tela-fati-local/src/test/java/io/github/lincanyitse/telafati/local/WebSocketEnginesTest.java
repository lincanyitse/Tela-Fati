package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class WebSocketEnginesTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    private static void sendEvent(MiniWsServer.Connection c, String type, Map<String, Object> extra)
            throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("event_id", "srv-" + System.nanoTime());
        if (extra != null) m.putAll(extra);
        c.sendText(Json.stringify(m));
    }

    @Test
    void qwenRealtimeTtsWebSocketStreamsAlignedPcmAndCompletesOnce() throws Exception {
        byte[] pcm = TestAudioFixtures.sinePcm(24000, 440, 0.4);
        List<String> receivedTypes = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<Map<String, Object>> sessionCfg = new AtomicReference<>();
        AtomicReference<String> authHeader = new AtomicReference<>();
        AtomicReference<String> requestPath = new AtomicReference<>();
        AtomicInteger completeEventsAfterClose = new AtomicInteger();

        try (MiniWsServer server =
                new MiniWsServer(
                        new MiniWsServer.Listener() {
                            @Override
                            public void onOpen(MiniWsServer.Connection conn) {
                                authHeader.set(conn.headers().get("authorization"));
                                requestPath.set(conn.path());
                            }

                            @Override
                            public void onText(MiniWsServer.Connection conn, String text) {
                                try {
                                    Map<String, Object> json = Json.parseObject(text);
                                    String type = Json.str(json.get("type"), "");
                                    receivedTypes.add(type);
                                    if ("session.update".equals(type)) {
                                        sessionCfg.set(Json.asObject(json.get("session")));
                                        sendEvent(
                                                conn,
                                                "session.updated",
                                                Map.of("session", Map.of("id", "sess-1")));
                                    } else if ("session.finish".equals(type)) {
                                        byte[] s1 = Arrays.copyOfRange(pcm, 0, 301);
                                        byte[] s2 = Arrays.copyOfRange(pcm, 301, 5013);
                                        byte[] s3 = Arrays.copyOfRange(pcm, 5013, pcm.length);
                                        sendEvent(
                                                conn,
                                                "response.audio.delta",
                                                Map.of(
                                                        "delta",
                                                        Base64.getEncoder().encodeToString(s1)));
                                        sendEvent(
                                                conn,
                                                "response.audio.delta",
                                                Map.of(
                                                        "delta",
                                                        Base64.getEncoder().encodeToString(s2)));
                                        sendEvent(
                                                conn,
                                                "response.audio.delta",
                                                Map.of(
                                                        "delta",
                                                        Base64.getEncoder().encodeToString(s3)));
                                        sendEvent(conn, "session.finished", Map.of());
                                    }
                                } catch (IOException e) {
                                    conn.abort();
                                }
                            }
                        })) {

            try (QwenRealtimeTtsEngine tts =
                    new QwenRealtimeTtsEngine(
                            server.wsBase(),
                            "sk-ws-key",
                            null,
                            "Cherry",
                            "commit",
                            "Chinese",
                            "pcm",
                            24000,
                            "温柔地说",
                            Map.of("speech_rate", 1.1),
                            null,
                            HTTP_CLIENT,
                            5,
                            10)) {
                assertEquals("pcm16", tts.outputEncoding());
                assertEquals(24000, tts.outputSampleRate());
                byte[] out = tts.synthesize("你好，千问实时语音", Map.of());
                assertArrayEquals(pcm, out, "WebSocket delta 分块（含奇数字节边界）拼接后必须逐字节相等");
            }

            assertEquals("Bearer sk-ws-key", authHeader.get());
            assertTrue(
                    requestPath.get().contains("model=qwen3-tts-flash-realtime"),
                    requestPath.get());
            assertNotNull(sessionCfg.get());
            assertEquals("Cherry", sessionCfg.get().get("voice"));
            assertEquals("pcm", sessionCfg.get().get("response_format"));
            assertEquals("Chinese", sessionCfg.get().get("language_type"));
            assertEquals("温柔地说", sessionCfg.get().get("instructions"));
            assertEquals(1.1, ((Number) sessionCfg.get().get("speech_rate")).doubleValue(), 0.0001);

            int idxUpdate = receivedTypes.indexOf("session.update");
            int idxAppend = receivedTypes.indexOf("input_text_buffer.append");
            int idxCommit = receivedTypes.indexOf("input_text_buffer.commit");
            int idxFinish = receivedTypes.indexOf("session.finish");
            assertTrue(
                    idxUpdate >= 0
                            && idxUpdate < idxAppend
                            && idxAppend < idxCommit
                            && idxCommit < idxFinish,
                    "客户端事件顺序必须满足官方协议: " + receivedTypes);
            assertTrue(completeEventsAfterClose.get() == 0);
        }
    }

    @Test
    void qwenRealtimeTtsExtraSessionPrecedenceAndProtectedSampleRate() throws Exception {
        byte[] pcm = new byte[480];
        AtomicReference<Map<String, Object>> sessionSeen = new AtomicReference<>();
        try (MiniWsServer server =
                        new MiniWsServer(
                                new MiniWsServer.Listener() {
                                    @Override
                                    public void onOpen(MiniWsServer.Connection conn) {}

                                    @Override
                                    public void onText(MiniWsServer.Connection conn, String text) {
                                        try {
                                            String type =
                                                    Json.strAt(Json.parseObject(text), "", "type");
                                            if ("session.update".equals(type)) {
                                                sessionSeen.set(
                                                        Json.asObject(
                                                                Json.parseObject(text)
                                                                        .get("session")));
                                                sendEvent(
                                                        conn,
                                                        "session.updated",
                                                        Map.of("session", Map.of()));
                                            } else if ("session.finish".equals(type)) {
                                                sendEvent(
                                                        conn,
                                                        "response.audio.delta",
                                                        Map.of(
                                                                "delta",
                                                                Base64.getEncoder()
                                                                        .encodeToString(pcm)));
                                                sendEvent(conn, "session.finished", Map.of());
                                            }
                                        } catch (IOException e) {
                                            conn.abort();
                                        }
                                    }
                                });
                QwenRealtimeTtsEngine tts =
                        new QwenRealtimeTtsEngine(
                                server.wsBase(),
                                "sk-ws",
                                null,
                                "Cherry",
                                "commit",
                                "Auto",
                                "pcm",
                                24000,
                                null,
                                Map.of(
                                        "voice",
                                        "fromExtra",
                                        "sample_rate",
                                        48000,
                                        "speech_rate",
                                        1.2),
                                null,
                                HTTP_CLIENT,
                                5,
                                10)) {
            byte[] out = tts.synthesize("你好", Map.of("voice", "fromOptions"));
            assertArrayEquals(pcm, out);
            assertEquals(
                    "fromOptions",
                    sessionSeen.get().get("voice"),
                    "单次 options.voice 优先于 extra-session");
            assertEquals(
                    24000,
                    ((Number) sessionSeen.get().get("sample_rate")).intValue(),
                    "extra-session 不得篡改引擎声明的 sample_rate");
            assertEquals(
                    1.2, ((Number) sessionSeen.get().get("speech_rate")).doubleValue(), 0.0001);
        }
    }

    @Test
    void qwenRealtimeTtsErrorEventFailsOnceWithServerMessage() throws Exception {
        try (MiniWsServer server =
                        new MiniWsServer(
                                new MiniWsServer.Listener() {
                                    @Override
                                    public void onOpen(MiniWsServer.Connection conn) {}

                                    @Override
                                    public void onText(MiniWsServer.Connection conn, String text) {
                                        try {
                                            String type =
                                                    Json.strAt(Json.parseObject(text), "", "type");
                                            if ("session.update".equals(type)) {
                                                sendEvent(
                                                        conn,
                                                        "session.updated",
                                                        Map.of("session", Map.of()));
                                            } else if ("session.finish".equals(type)) {
                                                sendEvent(
                                                        conn,
                                                        "error",
                                                        Map.of(
                                                                "error",
                                                                Map.of(
                                                                        "code",
                                                                        "invalid_value",
                                                                        "message",
                                                                        "voice not supported by model")));
                                            }
                                        } catch (IOException e) {
                                            conn.abort();
                                        }
                                    }
                                });
                QwenRealtimeTtsEngine tts =
                        new QwenRealtimeTtsEngine(server.wsBase(), "sk-bad", null, "BadVoice")) {
            CompletionException ex =
                    assertThrows(CompletionException.class, () -> tts.synthesize("你好", Map.of()));
            assertTrue(ex.getCause().getMessage().contains("voice not supported by model"));
            assertFalse(ex.getCause().getMessage().contains("sk-bad"), "错误消息不得包含 API Key");
        }
    }

    @Test
    void qwenRealtimeTtsSubscriptionCancelStopsDeliveryImmediately() throws Exception {
        byte[] chunk = new byte[960];
        try (MiniWsServer server =
                new MiniWsServer(
                        new MiniWsServer.Listener() {
                            @Override
                            public void onOpen(MiniWsServer.Connection conn) {}

                            @Override
                            public void onText(MiniWsServer.Connection conn, String text) {
                                String type = Json.strAt(Json.parseObject(text), "", "type");
                                if ("session.update".equals(type)) {
                                    try {
                                        sendEvent(
                                                conn,
                                                "session.updated",
                                                Map.of("session", Map.of()));
                                    } catch (IOException e) {
                                        conn.abort();
                                    }
                                } else if ("input_text_buffer.commit".equals(type)) {
                                    new Thread(
                                                    () -> {
                                                        try {
                                                            for (int i = 0; i < 10; i++) {
                                                                sendEvent(
                                                                        conn,
                                                                        "response.audio.delta",
                                                                        Map.of(
                                                                                "delta",
                                                                                Base64.getEncoder()
                                                                                        .encodeToString(
                                                                                                chunk)));
                                                                Thread.sleep(60);
                                                            }
                                                        } catch (Exception ignored) {
                                                            // 客户端打断 abort 后发送失败属于预期
                                                        }
                                                    },
                                                    "mock-tts-delta-sender")
                                            .start();
                                }
                            }
                        })) {
            QwenRealtimeTtsEngine tts =
                    new QwenRealtimeTtsEngine(server.wsBase(), "sk-ws", null, null);
            AtomicInteger count = new AtomicInteger();
            CountDownLatch gotFirst = new CountDownLatch(1);
            tts.synthesizeStream("打断测试", Map.of())
                    .subscribe(
                            new Flow.Subscriber<>() {
                                private Flow.Subscription sub;

                                @Override
                                public void onSubscribe(Flow.Subscription subscription) {
                                    this.sub = subscription;
                                    subscription.request(Long.MAX_VALUE);
                                }

                                @Override
                                public void onNext(byte[] item) {
                                    count.incrementAndGet();
                                    sub.cancel();
                                    gotFirst.countDown();
                                }

                                @Override
                                public void onError(Throwable throwable) {}

                                @Override
                                public void onComplete() {}
                            });
            assertTrue(gotFirst.await(5, TimeUnit.SECONDS));
            Thread.sleep(800);
            assertEquals(1, count.get(), "cancel 后不得再向订阅者投递后续音频块");
            tts.close();
        }
    }

    @Test
    void qwenRealtimeAsrManualAndServerVadModesWorkOverWebSocket() throws Exception {
        byte[] segPcm = TestAudioFixtures.sinePcm(16000, 300, 0.25);
        SpeechSegment seg = new SpeechSegment(segPcm, 16000, 0, 250);
        List<byte[]> uploadedList = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<String> authHdr = new AtomicReference<>();
        AtomicReference<String> betaHdr = new AtomicReference<>();

        try (MiniWsServer server =
                new MiniWsServer(
                        new MiniWsServer.Listener() {
                            @Override
                            public void onOpen(MiniWsServer.Connection conn) {
                                authHdr.set(conn.headers().get("authorization"));
                                betaHdr.set(conn.headers().get("openai-beta"));
                                conn.attrs.put("audio", new ByteArrayOutputStream());
                                conn.attrs.put("commits", new AtomicInteger());
                            }

                            @Override
                            public void onText(MiniWsServer.Connection conn, String text) {
                                try {
                                    Map<String, Object> json = Json.parseObject(text);
                                    String type = Json.str(json.get("type"), "");
                                    switch (type) {
                                        case "session.update" -> {
                                            conn.attrs.put("session", json.get("session"));
                                            sendEvent(
                                                    conn,
                                                    "session.updated",
                                                    Map.of("session", Map.of()));
                                        }
                                        case "input_audio_buffer.append" -> {
                                            byte[] pcm =
                                                    Base64.getDecoder()
                                                            .decode(
                                                                    Json.str(
                                                                            json.get("audio"), ""));
                                            ((ByteArrayOutputStream) conn.attrs.get("audio"))
                                                    .writeBytes(pcm);
                                        }
                                        case "input_audio_buffer.commit" -> {
                                            ((AtomicInteger) conn.attrs.get("commits"))
                                                    .incrementAndGet();
                                            sendEvent(
                                                    conn,
                                                    "conversation.item.input_audio_transcription.text",
                                                    Map.of("text", "你好", "stash", "呀"));
                                            sendEvent(
                                                    conn,
                                                    "conversation.item.input_audio_transcription.completed",
                                                    Map.of("transcript", "你好呀"));
                                        }
                                        case "session.finish" -> {
                                            uploadedList.add(
                                                    ((ByteArrayOutputStream)
                                                                    conn.attrs.get("audio"))
                                                            .toByteArray());
                                            Map<String, Object> s =
                                                    Json.asObject(conn.attrs.get("session"));
                                            boolean vad =
                                                    Json.asObject(s.get("turn_detection")) != null;
                                            if (vad) {
                                                sendEvent(
                                                        conn,
                                                        "conversation.item.input_audio_transcription.completed",
                                                        Map.of("transcript", "服务端VAD结果"));
                                            }
                                            sendEvent(conn, "session.finished", Map.of());
                                        }
                                        default -> {
                                            // 其余客户端帧忽略
                                        }
                                    }
                                } catch (Exception e) {
                                    throw new RuntimeException(e);
                                }
                            }
                        })) {

            try (QwenRealtimeAsrEngine manual =
                    new QwenRealtimeAsrEngine(
                            server.wsBase(),
                            "sk-asr-ws",
                            null,
                            16000,
                            "zh",
                            null,
                            "manual",
                            0.2,
                            800,
                            "ws-test",
                            Map.of(),
                            HTTP_CLIENT,
                            5,
                            15)) {
                String text = manual.transcribe(seg);
                assertEquals("你好呀", text);
                assertEquals("Bearer sk-asr-ws", authHdr.get());
                assertEquals("realtime=v1", betaHdr.get());
                assertFalse(uploadedList.isEmpty());
                assertArrayEquals(segPcm, uploadedList.get(0), "上行 append Base64 解码后的 PCM 必须与输入一致");

                List<TelaFatiEvent> events =
                        FlowCollectors.collectList(
                                manual.transcribe(FlowPublishers.fromIterable(List.of(seg))),
                                Duration.ofSeconds(10));
                List<String> partials = new ArrayList<>();
                List<String> finals = new ArrayList<>();
                for (TelaFatiEvent e : events) {
                    if (e instanceof TranscriptEvent t) {
                        if (t.isPartial()) partials.add(t.text());
                        else finals.add(t.text());
                    }
                }
                assertTrue(partials.contains("你好呀"), "text+stash 应作为 partial 快照发出: " + partials);
                assertEquals(List.of("你好呀"), finals);
            }

            try (QwenRealtimeAsrEngine vad =
                    new QwenRealtimeAsrEngine(
                            server.wsBase(),
                            "sk-asr-ws",
                            null,
                            16000,
                            null,
                            "热词测试",
                            "server_vad",
                            0.3,
                            500,
                            null,
                            Map.of(),
                            HTTP_CLIENT,
                            5,
                            15)) {
                String text = vad.transcribe(seg);
                assertEquals("服务端VAD结果", text, "server_vad 模式不应发 commit，而由服务端切句并在 finish 后给结果");
            }
        }
    }

    @Test
    void qwenRealtimeAsrServerVadOmitsCommitInPayload() throws Exception {
        AtomicReference<Map<String, Object>> capturedSession = new AtomicReference<>();
        List<String> clientTypes = Collections.synchronizedList(new ArrayList<>());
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
                                            clientTypes.add(type);
                                            if ("session.update".equals(type)) {
                                                capturedSession.set(
                                                        Json.asObject(json.get("session")));
                                                sendEvent(
                                                        conn,
                                                        "session.updated",
                                                        Map.of("session", Map.of()));
                                            } else if ("session.finish".equals(type)) {
                                                sendEvent(conn, "session.finished", Map.of());
                                            }
                                        } catch (IOException e) {
                                            conn.abort();
                                        }
                                    }
                                });
                QwenRealtimeAsrEngine vad =
                        new QwenRealtimeAsrEngine(
                                server.wsBase(),
                                "sk-ws",
                                null,
                                16000,
                                null,
                                null,
                                "server_vad",
                                0.25,
                                400,
                                null,
                                Map.of(),
                                HTTP_CLIENT,
                                5,
                                10)) {
            SpeechSegment emptyish = new SpeechSegment(new byte[640], 16000, 0, 20);
            String out = vad.transcribe(emptyish);
            assertEquals("", out);
            assertFalse(clientTypes.contains("input_audio_buffer.commit"), "VAD 模式禁止发送 commit");
            Map<String, Object> td = Json.asObject(capturedSession.get().get("turn_detection"));
            assertNotNull(td);
            assertEquals("server_vad", td.get("type"));
            assertEquals(400, ((Number) td.get("silence_duration_ms")).intValue());
        }
    }

    @Test
    void cosyVoiceWsTtsDuplexBinaryAudioAndTaskLifecycle() throws Exception {
        byte[] pcm = TestAudioFixtures.sinePcm(24000, 440, 0.3);
        AtomicReference<String> runTaskPayload = new AtomicReference<>();
        AtomicReference<String> continuedText = new AtomicReference<>();
        AtomicReference<String> authSeen = new AtomicReference<>();
        AtomicReference<String> pathSeen = new AtomicReference<>();

        try (MiniWsServer server =
                new MiniWsServer(
                        new MiniWsServer.Listener() {
                            @Override
                            public void onOpen(MiniWsServer.Connection conn) {
                                authSeen.set(conn.headers().get("authorization"));
                                pathSeen.set(conn.path());
                                conn.attrs.put("taskId", "");
                            }

                            @Override
                            public void onText(MiniWsServer.Connection conn, String text) {
                                try {
                                    Map<String, Object> json = Json.parseObject(text);
                                    String action = Json.strAt(json, "", "header", "action");
                                    String taskId = Json.strAt(json, null, "header", "task_id");
                                    if ("run-task".equals(action)) {
                                        runTaskPayload.set(Json.stringify(json.get("payload")));
                                        conn.attrs.put("taskId", taskId);
                                        conn.sendText(
                                                "{\"header\":{\"task_id\":\""
                                                        + taskId
                                                        + "\",\"event\":\"task-started\"},\"payload\":{}}");
                                    } else if ("continue-task".equals(action)) {
                                        if (!taskId.equals(conn.attrs.get("taskId"))) {
                                            conn.abort();
                                            return;
                                        }
                                        continuedText.set(
                                                Json.strAt(json, null, "payload", "input", "text"));
                                    } else if ("finish-task".equals(action)) {
                                        if (!taskId.equals(conn.attrs.get("taskId"))) {
                                            conn.abort();
                                            return;
                                        }
                                        conn.sendBinary(Arrays.copyOfRange(pcm, 0, 307));
                                        conn.sendBinary(Arrays.copyOfRange(pcm, 307, pcm.length));
                                        conn.sendText(
                                                "{\"header\":{\"task_id\":\""
                                                        + taskId
                                                        + "\",\"event\":\"task-finished\"},\"payload\":{}}");
                                    }
                                } catch (IOException e) {
                                    conn.abort();
                                }
                            }
                        })) {
            try (CosyVoiceWsTtsEngine tts =
                    new CosyVoiceWsTtsEngine(server.wsBase(), "sk-cosy", null, "longanyang")) {
                assertEquals("pcm16", tts.outputEncoding());
                byte[] out = tts.synthesize("你好 CosyVoice", Map.of());
                assertArrayEquals(pcm, out, "CosyVoice 二进制帧拼接收齐（含奇数字节块）后必须等于原始 PCM");
                assertEquals("你好 CosyVoice", continuedText.get());
                assertEquals(
                        "longanyang",
                        Json.strAt(
                                Json.parseObject(runTaskPayload.get()),
                                null,
                                "parameters",
                                "voice"));

                byte[] out2 = tts.synthesize("第二句", Map.of("voice", "custom-voice"));
                assertArrayEquals(pcm, out2);
                assertEquals("第二句", continuedText.get());
                assertEquals(
                        "custom-voice",
                        Json.strAt(
                                Json.parseObject(runTaskPayload.get()),
                                null,
                                "parameters",
                                "voice"),
                        "单次 options.voice 必须真实传入 run-task.parameters.voice");
            }
            assertEquals("Bearer sk-cosy", authSeen.get());
            assertEquals("/api-ws/v1/inference", pathSeen.get(), "双工 WS 路径正确且不在 query 传 model");
            Map<String, Object> payload = Json.parseObject(runTaskPayload.get());
            assertEquals("SpeechSynthesizer", payload.get("function"));
            assertEquals("tts", payload.get("task"));
            assertTrue(payload.get("input") instanceof Map);
        }
    }

    @Test
    void cosyVoiceWsTtsTaskFailedPropagatesErrorMessage() throws Exception {
        try (MiniWsServer server =
                        new MiniWsServer(
                                new MiniWsServer.Listener() {
                                    @Override
                                    public void onOpen(MiniWsServer.Connection conn) {}

                                    @Override
                                    public void onText(MiniWsServer.Connection conn, String text) {
                                        String action =
                                                Json.strAt(
                                                        Json.parseObject(text),
                                                        "",
                                                        "header",
                                                        "action");
                                        String taskId =
                                                Json.strAt(
                                                        Json.parseObject(text),
                                                        "",
                                                        "header",
                                                        "task_id");
                                        if ("run-task".equals(action)) {
                                            try {
                                                conn.sendText(
                                                        "{\"header\":{\"task_id\":\""
                                                                + taskId
                                                                + "\",\"event\":\"task-failed\",\"error_code\":\"InvalidVoice\",\"error_message\":\"音色不存在\"},\"payload\":{}}");
                                            } catch (IOException e) {
                                                conn.abort();
                                            }
                                        }
                                    }
                                });
                CosyVoiceWsTtsEngine tts =
                        new CosyVoiceWsTtsEngine(server.wsBase(), "sk-cosy", null, "bad-voice")) {
            CompletionException ex =
                    assertThrows(CompletionException.class, () -> tts.synthesize("你好", Map.of()));
            assertTrue(ex.getCause().getMessage().contains("音色不存在"));
            assertTrue(ex.getCause().getMessage().contains("InvalidVoice"));
        }
    }

    @Test
    void paraformerWsAsrStreamsBinaryPcmAndSentenceEvents() throws Exception {
        byte[] pcm = TestAudioFixtures.sinePcm(16000, 300, 0.2);
        SpeechSegment seg = new SpeechSegment(pcm, 16000, 0, 200);
        AtomicReference<Map<String, Object>> runPayload = new AtomicReference<>();
        AtomicReference<byte[]> uploadedAudio = new AtomicReference<>();

        try (MiniWsServer server =
                new MiniWsServer(
                        new MiniWsServer.Listener() {
                            @Override
                            public void onOpen(MiniWsServer.Connection conn) {
                                conn.attrs.put("pcm", new ByteArrayOutputStream());
                            }

                            @Override
                            public void onBinary(MiniWsServer.Connection conn, byte[] data) {
                                ((ByteArrayOutputStream) conn.attrs.get("pcm")).writeBytes(data);
                            }

                            @Override
                            public void onText(MiniWsServer.Connection conn, String text) {
                                try {
                                    Map<String, Object> json = Json.parseObject(text);
                                    String action = Json.strAt(json, "", "header", "action");
                                    String taskId = Json.strAt(json, null, "header", "task_id");
                                    if ("run-task".equals(action)) {
                                        runPayload.set(Json.asObject(json.get("payload")));
                                        conn.sendText(
                                                "{\"header\":{\"task_id\":\""
                                                        + taskId
                                                        + "\",\"event\":\"task-started\"},\"payload\":{}}");
                                    } else if ("finish-task".equals(action)) {
                                        uploadedAudio.set(
                                                ((ByteArrayOutputStream) conn.attrs.get("pcm"))
                                                        .toByteArray());
                                        String sent =
                                                "{\"header\":{\"task_id\":\""
                                                        + taskId
                                                        + "\",\"event\":\"result-generated\"},\"payload\":{\"output\":{\"sentence\":{\"text\":\"今天天气\",\"sentence_end\":false}}}}";
                                        conn.sendText(sent);
                                        conn.sendText(
                                                sent.replace("false", "true")
                                                        .replace("今天天气", "今天天气很好"));
                                        conn.sendText(
                                                "{\"header\":{\"task_id\":\""
                                                        + taskId
                                                        + "\",\"event\":\"task-finished\"},\"payload\":{}}");
                                    }
                                } catch (IOException e) {
                                    conn.abort();
                                }
                            }
                        })) {
            try (ParaformerWsAsrEngine asr =
                    new ParaformerWsAsrEngine(server.wsBase(), "sk-pf", null)) {
                String text = asr.transcribe(seg);
                assertEquals("今天天气很好", text);
                assertArrayEquals(pcm, uploadedAudio.get(), "上行二进制帧拼接后必须是精确 PCM 字节");

                List<TranscriptEvent> events =
                        FlowCollectors.<TelaFatiEvent>collectList(
                                        asr.transcribe(FlowPublishers.fromIterable(List.of(seg))),
                                        Duration.ofSeconds(10))
                                .stream()
                                .filter(TranscriptEvent.class::isInstance)
                                .map(TranscriptEvent.class::cast)
                                .toList();
                assertEquals(1, events.stream().filter(t -> !t.isPartial()).count());
                assertTrue(events.stream().anyMatch(TranscriptEvent::isPartial));
            }
            Map<String, Object> p = runPayload.get();
            assertEquals("asr", p.get("task"));
            assertEquals("recognition", p.get("function"));
            assertNotNull(p.get("input"), "payload.input 必填，缺失会被官方网关拒绝");
            assertEquals("paraformer-realtime-v2", p.get("model"));
        }
    }

    @Test
    void webSocketHandshake401FailureSurfacesError() throws Exception {
        try (MiniWsServer server =
                        new MiniWsServer(
                                401,
                                new MiniWsServer.Listener() {
                                    @Override
                                    public void onOpen(MiniWsServer.Connection conn) {}

                                    @Override
                                    public void onText(MiniWsServer.Connection conn, String text) {}
                                });
                QwenRealtimeTtsEngine tts =
                        new QwenRealtimeTtsEngine(server.wsBase(), "bad-key", null, null)) {
            CompletionException ex =
                    assertThrows(CompletionException.class, () -> tts.synthesize("你好", Map.of()));
            assertNotNull(ex.getCause());
            assertFalse(ex.getCause().getMessage().contains("bad-key"), "握手失败消息不得回显 API Key");
        }
    }
}
