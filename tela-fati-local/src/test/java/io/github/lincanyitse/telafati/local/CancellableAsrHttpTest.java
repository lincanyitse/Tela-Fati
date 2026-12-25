package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.json.Json;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class CancellableAsrHttpTest {

    private static final String FAKE_KEY = "sk-test-fake-key-12345";
    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();
    private static final SpeechSegment SEG = new SpeechSegment(pcm(800), 16000, 0, 50);

    enum Kind {
        OPENAI,
        DASHSCOPE
    }

    private HttpServer server;
    private ExecutorService serverExecutor;
    private volatile HttpHandler handler;
    private final AtomicInteger requestCount = new AtomicInteger();

    private void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor =
                Executors.newCachedThreadPool(r -> {
                    Thread t = new Thread(r, "cancellable-asr-http-test");
                    t.setDaemon(true);
                    return t;
                });
        server.setExecutor(serverExecutor);
        server.createContext(
                "/",
                ex -> {
                    requestCount.incrementAndGet();
                    HttpHandler h = handler;
                    if (h != null) {
                        h.handle(ex);
                    } else {
                        ex.sendResponseHeaders(500, -1);
                        ex.close();
                    }
                });
        server.start();
    }

    private void stopServer() {
        if (server != null) server.stop(0);
        if (serverExecutor != null) serverExecutor.shutdownNow();
    }

    private static byte[] pcm(int samples) {
        byte[] out = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            out[i * 2] = (byte) (i * 7);
            out[i * 2 + 1] = (byte) (i & 0x3F);
        }
        return out;
    }

    private static AsrEngine createEngine(Kind kind, String base, Duration requestTimeout) {
        if (kind == Kind.OPENAI) {
            return new OpenAiAsrEngine(
                    base, FAKE_KEY, null, null, null, HTTP_CLIENT, requestTimeout);
        }
        return new DashScopeAsrEngine(
                base, FAKE_KEY, null, null, true, Map.of(), HTTP_CLIENT, requestTimeout);
    }

    private static String okJson(Kind kind, String text) {
        if (kind == Kind.OPENAI) return Json.stringify(Map.of("text", text));
        return Json.stringify(
                Map.of("choices", List.of(Map.of("message", Map.of("content", text)))));
    }

    private static void writeJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        try {
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
        } catch (IOException ignored) {
            // 客户端已中止时写回失败属预期
        } finally {
            ex.close();
        }
    }

    /** 发 200 头后以 30ms 间隔慢速吐数据块：一旦客户端真正断开底层连接，后续写流会抛 IOException 并触发 latch。 */
    private void runTrickle(CountDownLatch serverSawDisconnect) {
        handler =
                ex -> {
                    ex.getRequestBody().readAllBytes();
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    OutputStream out = ex.getResponseBody();
                    byte[] chunk = new byte[4096];
                    boolean aborted = false;
                    try {
                        ex.sendResponseHeaders(200, 0);
                        for (int i = 0; i < 160; i++) {
                            out.write(chunk);
                            out.flush();
                            Thread.sleep(30);
                        }
                    } catch (IOException e) {
                        aborted = true;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        ex.close();
                        if (aborted) serverSawDisconnect.countDown();
                    }
                };
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void timeoutImmediatelyAbortsUnderlyingHttpConnection(Kind kind) throws Exception {
        startServer();
        try {
            CountDownLatch serverSawDisconnect = new CountDownLatch(1);
            runTrickle(serverSawDisconnect);
            try (AsrEngine engine = createEngine(kind, base(), Duration.ofSeconds(120))) {
                long start = System.nanoTime();
                IllegalStateException ex =
                        assertThrows(
                                IllegalStateException.class,
                                () -> engine.transcribe(SEG, Duration.ofMillis(300), () -> false));
                long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

                assertTrue(
                        ex.getMessage() != null && ex.getMessage().contains("超时"),
                        "超时应抛出明确超时异常，实际: " + ex.getMessage());
                assertTrue(elapsedMs < 2000, "超时后应在 2s 内返回而非傻等 120s，实际耗时 " + elapsedMs + "ms");
                assertNoSecret(ex);
                assertTrue(
                        serverSawDisconnect.await(2, TimeUnit.SECONDS),
                        "超时后底层 HTTP 连接必须被关闭（服务端写流应失败断开）");
            }
        } finally {
            stopServer();
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void cancelledTrueAbortsInFlightHttpRequest(Kind kind) throws Exception {
        startServer();
        try {
            CountDownLatch serverSawDisconnect = new CountDownLatch(1);
            runTrickle(serverSawDisconnect);
            try (AsrEngine engine = createEngine(kind, base(), Duration.ofSeconds(60))) {
                AtomicBoolean cancelFlag = new AtomicBoolean(false);
                Thread.ofPlatform()
                        .daemon(true)
                        .start(() -> {
                            try {
                                Thread.sleep(150);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                            cancelFlag.set(true);
                        });

                long start = System.nanoTime();
                IllegalStateException ex =
                        assertThrows(
                                IllegalStateException.class,
                                () ->
                                        engine.transcribe(
                                                SEG, Duration.ofSeconds(60), cancelFlag::get));
                long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

                assertTrue(
                        ex.getMessage() != null && ex.getMessage().contains("取消"),
                        "外部取消应抛出明确已取消异常，实际: " + ex.getMessage());
                assertTrue(elapsedMs < 2000, "取消后应在 2s 内返回，实际 " + elapsedMs + "ms");
                assertNoSecret(ex);
                assertTrue(serverSawDisconnect.await(2, TimeUnit.SECONDS), "取消后底层连接应断开");
            }
        } finally {
            stopServer();
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void alreadyCancelledDoesNotSendHttpRequest(Kind kind) throws Exception {
        startServer();
        try {
            handler = ex -> writeJson(ex, 200, okJson(kind, "不应到达"));
            try (AsrEngine engine = createEngine(kind, base(), Duration.ofSeconds(30))) {
                IllegalStateException ex =
                        assertThrows(
                                IllegalStateException.class,
                                () -> engine.transcribe(SEG, Duration.ofSeconds(30), () -> true));
                assertTrue(ex.getMessage().contains("已取消"));
                assertEquals(0, requestCount.get(), "请求前已取消时不应发出 HTTP 请求");
            }
        } finally {
            stopServer();
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void cancellableOverloadReturnsTextAndHandlesHttpErrorWithoutLeakingKey(Kind kind)
            throws Exception {
        startServer();
        try {
            AtomicInteger mode = new AtomicInteger(0);
            handler =
                    ex -> {
                        ex.getRequestBody().readAllBytes();
                        if (mode.get() == 0) {
                            try {
                                Thread.sleep(200);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            writeJson(ex, 200, okJson(kind, "  你好识别  "));
                        } else {
                            writeJson(
                                    ex,
                                    503,
                                    "{\"error\":{\"message\":\"upstream busy\",\"code\":\"Busy\"}}");
                        }
                    };
            try (AsrEngine engine = createEngine(kind, base(), Duration.ofSeconds(60))) {
                assertEquals("你好识别", engine.transcribe(SEG, Duration.ofSeconds(3), () -> false));
                assertEquals(
                        "",
                        engine.transcribe(
                                new SpeechSegment(new byte[0], 16000, 0, 0),
                                Duration.ofSeconds(3),
                                null));

                mode.set(1);
                IllegalStateException err =
                        assertThrows(
                                IllegalStateException.class,
                                () -> engine.transcribe(SEG, Duration.ofSeconds(3), null));
                assertTrue(err.getMessage().contains("503"), err.getMessage());
                assertTrue(err.getMessage().contains("upstream busy"), err.getMessage());
                assertNoSecret(err);

                assertThrows(
                        IllegalArgumentException.class,
                        () -> engine.transcribe(SEG, Duration.ZERO, null));
            }
        } finally {
            stopServer();
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void legacyTranscribeKeepsConfiguredTimeoutAndBehavior(Kind kind) throws Exception {
        startServer();
        try {
            AtomicInteger slowMode = new AtomicInteger(0);
            handler =
                    ex -> {
                        ex.getRequestBody().readAllBytes();
                        try {
                            Thread.sleep(slowMode.get() == 0 ? 300 : 2000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        writeJson(ex, 200, okJson(kind, "旧接口结果"));
                    };
            String base = base();
            try (AsrEngine normal = createEngine(kind, base, Duration.ofSeconds(5))) {
                assertEquals("旧接口结果", normal.transcribe(SEG));
            }
            try (AsrEngine shortTimeout = createEngine(kind, base, Duration.ofMillis(350))) {
                slowMode.set(1);
                IllegalStateException ex =
                        assertThrows(
                                IllegalStateException.class, () -> shortTimeout.transcribe(SEG));
                assertTrue(
                        ex.getMessage() != null && ex.getMessage().contains("网络请求失败"),
                        "旧 transcribe 行为文案应保持不变，实际: " + ex.getMessage());
            }
        } finally {
            stopServer();
        }
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void assertNoSecret(Throwable err) {
        String msg = String.valueOf(err.getMessage());
        assertFalse(msg.contains(FAKE_KEY), "异常消息不得包含 api-key");
        assertFalse(msg.toLowerCase().contains("authorization"), "异常消息不得包含 Authorization");
    }
}
