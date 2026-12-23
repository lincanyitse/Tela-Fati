package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** JDK 内置 {@link WebSocket} 的公共封装：鉴权头、JSON 帧封装、顺序分片文本拼帧与流量窗口（request(1)）。零第三方依赖。 */
final class WsClientSupport {

    private WsClientSupport() {}

    static String newEventId() {
        return "event_" + UUID.randomUUID().toString().replace("-", "");
    }

    static String newTaskId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static String realtimeEventJson(String type, Map<String, Object> fields) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event_id", newEventId());
        m.put("type", type);
        if (fields != null) m.putAll(fields);
        return Json.stringify(m);
    }

    static String duplexActionJson(String action, String taskId, Map<String, Object> payload) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("action", action);
        header.put("task_id", taskId);
        header.put("streaming", "duplex");
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("header", header);
        root.put("payload", payload != null ? payload : Map.of());
        return Json.stringify(root);
    }

    static Map<String, String> buildHeaders(String apiKey, String workspaceId, boolean openAiBeta) {
        Map<String, String> h = new LinkedHashMap<>();
        if (apiKey != null && !apiKey.isBlank()) {
            h.put("Authorization", "Bearer " + apiKey.strip());
        }
        if (workspaceId != null && !workspaceId.isBlank()) {
            h.put("X-DashScope-WorkSpace", workspaceId.strip());
        }
        if (openAiBeta) h.put("OpenAI-Beta", "realtime=v1");
        return h;
    }

    static WebSocket connect(
            HttpClient client,
            URI uri,
            Map<String, String> headers,
            WebSocket.Listener listener,
            Duration connectTimeout)
            throws Exception {
        WebSocket.Builder b = client.newWebSocketBuilder().connectTimeout(connectTimeout);
        for (Map.Entry<String, String> e : headers.entrySet()) {
            b.header(e.getKey(), e.getValue());
        }
        return b.buildAsync(uri, listener).get(connectTimeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while ((cur instanceof CompletionException || cur instanceof ExecutionException)
                && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    static String errorSummary(Throwable t) {
        Throwable u = unwrap(t);
        String msg = u.getMessage();
        return u.getClass().getSimpleName() + (msg != null && !msg.isEmpty() ? ": " + msg : "");
    }

    static IllegalStateException taskFailedError(Map<String, Object> json) {
        String code = Json.strAt(json, null, "header", "error_code");
        String msg = Json.strAt(json, null, "header", "error_message");
        if (msg == null) msg = "未知错误";
        return new IllegalStateException(
                "DashScope WS 任务失败" + (code != null ? " [" + code + "]" : "") + ": " + msg);
    }

    static void countDownAll(CountDownLatch... latches) {
        for (CountDownLatch latch : latches) latch.countDown();
    }

    static void recordTransportError(
            AtomicReference<Throwable> errorRef,
            PushSubscription<?> sub,
            String label,
            Throwable error,
            CountDownLatch... latches) {
        if (!sub.isCancelled()) {
            errorRef.compareAndSet(
                    null,
                    new IllegalStateException(
                            label + " 异常: " + errorSummary(error), unwrap(error)));
        }
        countDownAll(latches);
    }

    /**
     * 统一处理 WebSocket CLOSE 回调：若尚未收到协议完成事件且不满足正常关闭码条件则记录错误，最后释放所有等待中的 latch。
     *
     * @param allowNormalCloseCode true 时状态码 1000 视为正常关闭（如 Qwen 系列收到完成事件后的正常关闭）；false 时未完成关闭一律记录错误
     */
    static void recordClose(
            AtomicReference<Throwable> errorRef,
            boolean finished,
            boolean allowNormalCloseCode,
            String label,
            int statusCode,
            String reason,
            CountDownLatch... latches) {
        boolean normalClose = allowNormalCloseCode && statusCode == WebSocket.NORMAL_CLOSURE;
        if (!finished && !normalClose) {
            errorRef.compareAndSet(
                    null,
                    new IllegalStateException(
                            label + ": code=" + statusCode + ", reason=" + reason));
        }
        countDownAll(latches);
    }

    /** 处理 WebSocket 帧拼包与 request(1) 窗口的监听器基类（JDK 保证同一 WebSocket 的回调串行执行）。 */
    abstract static class FrameListener implements WebSocket.Listener {
        private final StringBuilder textBuf = new StringBuilder();

        /** 连接打开并已完成首次 request(1) 后回调（在此发送首个控制帧）。 */
        abstract void onOpenFrame(WebSocket ws);

        /** 收到一条完整文本消息（已合并分片）。 */
        abstract void onTextFrame(WebSocket ws, String text);

        /** 收到二进制数据帧内容（音频流按字节拼接，分片直接下发给字节对齐器即可）。 */
        void onBinaryFrame(WebSocket ws, byte[] bytes) {
            // 默认忽略二进制帧：纯文本事件协议（如 Qwen 实时 ASR）无需处理二进制
        }

        /** 收到对端 CLOSE 帧。 */
        abstract void onClosed(int statusCode, String reason);

        /** 传输层异常或帧处理回调抛出的异常。 */
        abstract void onTransportError(Throwable error);

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
            try {
                onOpenFrame(webSocket);
            } catch (Throwable t) {
                onTransportError(t);
                webSocket.abort();
            }
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            textBuf.append(data);
            if (last) {
                String full = textBuf.toString();
                textBuf.setLength(0);
                try {
                    onTextFrame(webSocket, full);
                } catch (Throwable t) {
                    onTransportError(t);
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            try {
                onBinaryFrame(webSocket, bytes);
            } catch (Throwable t) {
                onTransportError(t);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            onClosed(statusCode, reason);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            onTransportError(error);
        }
    }
}
