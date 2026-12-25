package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TtsCancelTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();
    private static final byte[] CHUNK = pcmChunk(1600);

    private static byte[] pcmChunk(int samples) {
        byte[] b = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            b[i * 2] = (byte) (i * 13);
            b[i * 2 + 1] = (byte) (i * 5);
        }
        return b;
    }

    private static final class RecordingSubscriber implements Flow.Subscriber<byte[]> {
        final AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        final AtomicInteger nextCount = new AtomicInteger();
        final AtomicInteger completeCount = new AtomicInteger();
        final AtomicInteger errorCount = new AtomicInteger();
        final CountDownLatch firstNext = new CountDownLatch(1);
        final CountDownLatch subscribed = new CountDownLatch(1);

        @Override
        public void onSubscribe(Flow.Subscription sub) {
            subscription.set(sub);
            subscribed.countDown();
            sub.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(byte[] item) {
            if (subscription.get() == null) return;
            nextCount.incrementAndGet();
            firstNext.countDown();
        }

        @Override
        public void onError(Throwable throwable) {
            errorCount.incrementAndGet();
        }

        @Override
        public void onComplete() {
            completeCount.incrementAndGet();
        }
    }

    private static String firstFrame(Kind kind) {
        String b64 = Base64.getEncoder().encodeToString(CHUNK);
        if (kind == Kind.DASHSCOPE) {
            return "data: "
                    + Json.stringify(
                            Map.of(
                                    "request_id",
                                    "r1",
                                    "output",
                                    Map.of(
                                            "finish_reason",
                                            "",
                                            "audio",
                                            Map.of("data", b64, "url", ""))))
                    + "\n\n";
        }
        return "event: 352\r\ndata: {\"code\":0,\"data\":\"" + b64 + "\"}\r\n\r\n";
    }

    enum Kind {
        OPENAI,
        DASHSCOPE,
        VOLCENGINE
    }

    private static StreamingTtsEngine createHttpTts(Kind kind, String base) {
        return switch (kind) {
            case OPENAI ->
                    new OpenAiTtsEngine(
                            base,
                            "sk-fake-key",
                            null,
                            "alloy",
                            "pcm",
                            null,
                            null,
                            Map.of(),
                            HTTP_CLIENT,
                            Duration.ofSeconds(60));
            case DASHSCOPE ->
                    new DashScopeTtsEngine(
                            base,
                            "sk-fake-key",
                            null,
                            "Cherry",
                            "Auto",
                            24000,
                            null,
                            null,
                            Map.of(),
                            Map.of(),
                            HTTP_CLIENT,
                            Duration.ofSeconds(60));
            case VOLCENGINE ->
                    new VolcengineTtsEngine(
                            base + "/api/v3/tts/unidirectional/sse",
                            "sk-fake-key",
                            null,
                            null,
                            "res-1",
                            "speaker-1",
                            "pcm",
                            24000,
                            null,
                            null,
                            null,
                            null,
                            Map.of(),
                            HTTP_CLIENT,
                            Duration.ofSeconds(60));
        };
    }

    @Test
    void httpTtsCancelDuringStreamingClosesUpstreamConnection() throws Exception {
        for (Kind kind : Kind.values()) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ExecutorService pool =
                    Executors.newCachedThreadPool(r -> {
                        Thread t = new Thread(r, "tts-cancel-test-http");
                        t.setDaemon(true);
                        return t;
                    });
            server.setExecutor(pool);
            CountDownLatch serverSawDisconnect = new CountDownLatch(1);
            server.createContext(
                    "/",
                    ex -> {
                        ex.getRequestBody().readAllBytes();
                        if (kind == Kind.OPENAI) {
                            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                        } else {
                            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                        }
                        OutputStream out = ex.getResponseBody();
                        boolean broken = false;
                        try {
                            ex.sendResponseHeaders(200, 0);
                            writeFrame(kind, out);
                            for (int i = 0; i < 100; i++) {
                                writeFrame(kind, out);
                                Thread.sleep(30);
                            }
                        } catch (IOException e) {
                            broken = true;
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            ex.close();
                            if (broken) serverSawDisconnect.countDown();
                        }
                    });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            try (StreamingTtsEngine tts = createHttpTts(kind, base)) {
                RecordingSubscriber sub = new RecordingSubscriber();
                tts.synthesizeStream("你好", Map.of()).subscribe(sub);
                assertTrue(sub.firstNext.await(2, TimeUnit.SECONDS), kind + " 首块音频应在 2s 内到达");
                Flow.Subscription subscription = sub.subscription.get();
                subscription.cancel();
                subscription.cancel();

                assertTrue(
                        serverSawDisconnect.await(2, TimeUnit.SECONDS),
                        kind + " cancel() 后底层 HTTP 连接必须立即中止（服务端写流应断开）");
                int afterCancel = sub.nextCount.get();
                Thread.sleep(150);
                assertEquals(afterCancel, sub.nextCount.get(), kind + " cancel 之后不得再下发 onNext");
                assertEquals(0, sub.completeCount.get(), kind + " cancel 后不得 onComplete");
                assertEquals(0, sub.errorCount.get(), kind + " cancel 后不得 onError");
            } finally {
                server.stop(0);
                pool.shutdownNow();
            }
        }
    }

    private static void writeFrame(Kind kind, OutputStream out) throws IOException {
        if (kind == Kind.OPENAI) {
            out.write(CHUNK);
            out.flush();
        } else {
            byte[] bytes = firstFrame(kind).getBytes(StandardCharsets.UTF_8);
            out.write(bytes);
            out.flush();
        }
    }

    @Test
    void httpTtsCancelWhileWaitingForResponseHeadersAbortsRequest() throws Exception {
        for (Kind kind : Kind.values()) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ExecutorService pool =
                    Executors.newCachedThreadPool(r -> {
                        Thread t = new Thread(r, "tts-headers-cancel-test");
                        t.setDaemon(true);
                        return t;
                    });
            server.setExecutor(pool);
            CountDownLatch serverSawDisconnect = new CountDownLatch(1);
            CountDownLatch requestArrived = new CountDownLatch(1);
            AtomicLong firstHeaderWriteAtMs = new AtomicLong();
            server.createContext(
                    "/",
                    ex -> {
                        ex.getRequestBody().readAllBytes();
                        requestArrived.countDown();
                        boolean broken = false;
                        try {
                            // 先延迟 400ms 不发响应头，确保客户端在 cancel 时处于纯等待响应头阶段
                            Thread.sleep(400);
                            firstHeaderWriteAtMs.set(System.currentTimeMillis());
                            boolean headersSent = false;
                            for (int i = 0; i < 60; i++) {
                                try {
                                    OutputStream out = ex.getResponseBody();
                                    if (!headersSent) {
                                        ex.sendResponseHeaders(200, 0);
                                        headersSent = true;
                                    }
                                    writeFrame(kind, out);
                                    Thread.sleep(50);
                                } catch (IOException e) {
                                    broken = true;
                                    break;
                                }
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            ex.close();
                            if (broken) serverSawDisconnect.countDown();
                        }
                    });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            try (StreamingTtsEngine tts = createHttpTts(kind, base)) {
                RecordingSubscriber sub = new RecordingSubscriber();
                tts.synthesizeStream("你好", Map.of()).subscribe(sub);
                assertTrue(sub.subscribed.await(1, TimeUnit.SECONDS));
                assertTrue(requestArrived.await(2, TimeUnit.SECONDS), "服务端已收到请求但尚未回响应头");
                Thread.sleep(100);
                assertEquals(0, sub.nextCount.get(), kind + " 取消前服务端未发任何响应，不应收到数据");

                long cancelAtMs = System.currentTimeMillis();
                sub.subscription.get().cancel();
                assertTrue(
                        serverSawDisconnect.await(2, TimeUnit.SECONDS),
                        kind + " 等响应头阶段 cancel 也应立即中止底层 HTTP 连接");
                assertTrue(
                        firstHeaderWriteAtMs.get() > cancelAtMs,
                        kind + " 服务端首次写响应头必须发生在 cancel 之后，才证明取消发生在等响应头阶段");
                assertEquals(0, sub.nextCount.get());
                assertEquals(0, sub.completeCount.get());
                assertEquals(0, sub.errorCount.get());
            } finally {
                server.stop(0);
                pool.shutdownNow();
            }
        }
    }

    @Test
    void qwenRealtimeWsTtsCancelAbortsWebSocketImmediately() throws Exception {
        CountDownLatch serverClosed = new CountDownLatch(1);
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
                                                Map<String, Object> m = new LinkedHashMap<>();
                                                m.put("type", "session.updated");
                                                m.put("session", Map.of("id", "s1"));
                                                conn.sendText(Json.stringify(m));
                                            } else if ("session.finish".equals(type)) {
                                                // 发一块音频但故意不发 session.finished，让流保持打开
                                                Map<String, Object> m = new LinkedHashMap<>();
                                                m.put("type", "response.audio.delta");
                                                m.put(
                                                        "delta",
                                                        Base64.getEncoder().encodeToString(CHUNK));
                                                conn.sendText(Json.stringify(m));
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
                QwenRealtimeTtsEngine tts =
                        new QwenRealtimeTtsEngine(server.wsBase(), "sk-fake-key", null, "Cherry")) {
            RecordingSubscriber sub = new RecordingSubscriber();
            tts.synthesizeStream("你好", Map.of()).subscribe(sub);
            assertTrue(sub.firstNext.await(3, TimeUnit.SECONDS));
            sub.subscription.get().cancel();
            assertTrue(
                    serverClosed.await(2, TimeUnit.SECONDS),
                    "cancel() 应通过 ws.abort() 立即断开底层 WebSocket");
            assertEquals(0, sub.completeCount.get());
            assertEquals(0, sub.errorCount.get());
        }
    }

    @Test
    void cosyVoiceWsTtsCancelAbortsWebSocketImmediately() throws Exception {
        CountDownLatch serverClosed = new CountDownLatch(1);
        try (MiniWsServer server =
                        new MiniWsServer(
                                new MiniWsServer.Listener() {
                                    @Override
                                    public void onOpen(MiniWsServer.Connection conn) {}

                                    @Override
                                    public void onText(MiniWsServer.Connection conn, String text) {
                                        try {
                                            Map<String, Object> json = Json.parseObject(text);
                                            String action =
                                                    Json.strAt(json, "", "header", "action");
                                            String taskId =
                                                    Json.strAt(json, null, "header", "task_id");
                                            if ("run-task".equals(action)) {
                                                conn.sendText(
                                                        "{\"header\":{\"task_id\":\""
                                                                + taskId
                                                                + "\",\"event\":\"task-started\"},\"payload\":{}}");
                                            } else if ("finish-task".equals(action)) {
                                                // 只发一块二进制音频，不发 task-finished
                                                conn.sendBinary(CHUNK);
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
                CosyVoiceWsTtsEngine tts =
                        new CosyVoiceWsTtsEngine(
                                server.wsBase(), "sk-fake-key", null, "longanyang")) {
            RecordingSubscriber sub = new RecordingSubscriber();
            tts.synthesizeStream("你好", Map.of()).subscribe(sub);
            assertTrue(sub.firstNext.await(3, TimeUnit.SECONDS));
            sub.subscription.get().cancel();
            assertTrue(
                    serverClosed.await(2, TimeUnit.SECONDS),
                    "cancel() 应通过 ws.abort() 立即断开 CosyVoice WebSocket");
            assertEquals(0, sub.completeCount.get());
            assertEquals(0, sub.errorCount.get());
        }
    }
}
