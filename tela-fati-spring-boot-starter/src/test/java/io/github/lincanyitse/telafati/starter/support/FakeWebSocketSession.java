package io.github.lincanyitse.telafati.starter.support;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

/** 基于 JDK Proxy 的轻量 WebSocketSession 假实现：线程安全记录服务端发出的消息，测试无需启动 Tomcat。 */
public final class FakeWebSocketSession {

    private final String id = "fake-" + UUID.randomUUID().toString().substring(0, 8);
    public final HttpHeaders headers = new HttpHeaders();
    public final Map<String, Object> attributes = new ConcurrentHashMap<>();
    public final AtomicBoolean open = new AtomicBoolean(true);
    public final BlockingQueue<WebSocketMessage<?>> sent = new LinkedBlockingQueue<>();
    public final AtomicReference<CloseStatus> closeStatus = new AtomicReference<>();
    public final WebSocketSession session;

    public FakeWebSocketSession() {
        this.session =
                (WebSocketSession)
                        Proxy.newProxyInstance(
                                WebSocketSession.class.getClassLoader(),
                                new Class<?>[] {WebSocketSession.class},
                                (proxy, method, args) ->
                                        switch (method.getName()) {
                                            case "getId" -> id;
                                            case "getUri" -> URI.create("ws://localhost/test");
                                            case "getHandshakeHeaders" -> headers;
                                            case "getAttributes" -> attributes;
                                            case "isOpen" -> open.get();
                                            case "getCloseStatus" -> closeStatus.get();
                                            case "sendMessage" -> {
                                                if (!open.get())
                                                    throw new IllegalStateException(
                                                            "session is closed");
                                                sent.offer((WebSocketMessage<?>) args[0]);
                                                yield null;
                                            }
                                            case "close" -> {
                                                open.set(false);
                                                closeStatus.set(
                                                        args != null
                                                                        && args.length > 0
                                                                        && args[0]
                                                                                instanceof
                                                                                CloseStatus c
                                                                ? c
                                                                : CloseStatus.NORMAL);
                                                yield null;
                                            }
                                            case "toString" -> "FakeWebSocketSession(" + id + ")";
                                            case "hashCode" -> System.identityHashCode(proxy);
                                            case "equals" -> proxy == args[0];
                                            default -> defaultValue(method.getReturnType());
                                        });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (List.class.isAssignableFrom(type)) return List.of();
        return null;
    }

    /** 持续排空队列并收集 TextMessage 字符串，直到满足 predicate 或超时。 */
    public List<String> awaitTexts(Predicate<List<String>> doneCondition, long timeoutMs)
            throws InterruptedException {
        List<String> texts = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            WebSocketMessage<?> msg = sent.poll(50, TimeUnit.MILLISECONDS);
            if (msg instanceof TextMessage tm) texts.add(tm.getPayload());
            if (doneCondition.test(texts)) return texts;
        }
        return texts;
    }

    public static String textOf(WebSocketMessage<?> msg) {
        return ((TextMessage) msg).getPayload();
    }

    public static byte[] binaryBytes(WebSocketMessage<?> msg) {
        ByteBuffer bb = ((BinaryMessage) msg).getPayload().duplicate();
        byte[] out = new byte[bb.remaining()];
        bb.get(out);
        return out;
    }
}
