package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.json.Json;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

/** 云端 HTTP/SSE/WebSocket 引擎共享的协议小工具与订阅生命周期控制（包级私有，不暴露到模块外）。 */
final class StreamingHttpSupport {

    private static final Duration STREAM_IDLE_TIMEOUT = Duration.ofSeconds(60);

    private static final Map<Duration, HttpClient> SHARED_CLIENTS = new ConcurrentHashMap<>();

    private StreamingHttpSupport() {}

    static Duration connectTimeout() {
        return Duration.ofSeconds(10);
    }

    /** HttpClient 设计为跨请求共享：按 connectTimeout 复用连接池与 Selector 线程，同供应商多个引擎可共享 keep-alive 连接。 */
    static HttpClient newHttpClient(Duration connectTimeout) {
        Duration t = connectTimeout != null ? connectTimeout : connectTimeout();
        return SHARED_CLIENTS.computeIfAbsent(
                t, timeout -> HttpClient.newBuilder().connectTimeout(timeout).build());
    }

    static Thread newDaemonThread(String name, Runnable body) {
        Thread t = new Thread(body, name);
        t.setDaemon(true);
        return t;
    }

    static String stripTrailingSlash(String s) {
        String out = s;
        while (out.endsWith("/") && out.length() > 1) out = out.substring(0, out.length() - 1);
        return out;
    }

    static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    static String nonBlankOr(String value, String fallback) {
        String b = blankToNull(value);
        return b != null ? b : fallback;
    }

    /**
     * 把用户配置的 base-url 归一化为具体资源 URL。规则：
     *
     * <ul>
     *   <li>已经以目标资源后缀（如 {@code /chat/completions}）结尾：原样使用。
     *   <li>最后一段是版本段（如 {@code v1}、{@code v3}、{@code v4}、{@code v1beta}）或 {@code openai}（Gemini
     *       兼容根）： 直接拼资源后缀（避免把 {@code /api/v3} 错拼成 {@code /api/v3/v1/...}）。
     *   <li>否则在版本前缀（通常为 {@code /v1}）后拼资源后缀。
     * </ul>
     */
    static URI resolveEndpoint(String baseUrl, String versionPrefix, String resourceSuffix) {
        String b = stripTrailingSlash(baseUrl.strip());
        if (b.endsWith(resourceSuffix)) return URI.create(b);
        int slash = b.lastIndexOf('/');
        String last = slash >= 0 ? b.substring(slash + 1) : b;
        boolean versionSeg =
                last.length() >= 2 && last.charAt(0) == 'v' && Character.isDigit(last.charAt(1));
        if (versionSeg || last.equals("openai")) {
            return URI.create(b + resourceSuffix);
        }
        return URI.create(b + versionPrefix + resourceSuffix);
    }

    /**
     * 把 HTTP(S) 或 WS(S) 根地址转换为 WebSocket 地址。路径为空、{@code /v1}、{@code /api/v1} 或 {@code
     * /compatible-mode/v1} 时替换为默认 WS 路径；其它自定义路径保留（便于本地代理与测试）。若原始 query 尚未含 {@code model} 参数则追加（使用
     * {@code getRawQuery} 保留已有编码不重复转义）。
     */
    static URI resolveWebSocketEndpoint(
            String baseUrl, String defaultWsBase, String defaultPath, String model) {
        String raw = (baseUrl == null || baseUrl.isBlank()) ? defaultWsBase : baseUrl.strip();
        String withWsScheme;
        if (raw.startsWith("https://")) withWsScheme = "wss://" + raw.substring(8);
        else if (raw.startsWith("http://")) withWsScheme = "ws://" + raw.substring(7);
        else withWsScheme = raw;

        URI uri = URI.create(withWsScheme);
        String path = uri.getRawPath();
        if (path == null
                || path.isEmpty()
                || path.equals("/")
                || path.equals("/v1")
                || path.equals("/api/v1")
                || path.equals("/compatible-mode/v1")) {
            path = defaultPath;
        } else if (path.endsWith("/") && path.length() > 1) {
            path = path.substring(0, path.length() - 1);
        }
        String query = uri.getRawQuery();
        if (model != null && !model.isEmpty() && !hasRawQueryParam(query, "model")) {
            String modelParam = "model=" + URLEncoder.encode(model, StandardCharsets.UTF_8);
            query = query == null || query.isEmpty() ? modelParam : query + "&" + modelParam;
        }
        return URI.create(
                uri.getScheme()
                        + "://"
                        + uri.getRawAuthority()
                        + path
                        + (query != null ? "?" + query : ""));
    }

    private static boolean hasRawQueryParam(String rawQuery, String paramName) {
        if (rawQuery == null || rawQuery.isEmpty()) return false;
        for (String pair : rawQuery.split("&")) {
            if (pair.equals(paramName) || pair.startsWith(paramName + "=")) return true;
        }
        return false;
    }

    static HttpRequest.Builder baseRequest(URI uri, Duration timeout, String apiKey) {
        HttpRequest.Builder b =
                HttpRequest.newBuilder()
                        .uri(uri)
                        .timeout(timeout)
                        .header("Content-Type", "application/json");
        applyBearer(b, apiKey);
        return b;
    }

    static void applyBearer(HttpRequest.Builder builder, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey.strip());
        }
    }

    static String optionString(Map<String, Object> options, String key, String fallback) {
        return optionStringAny(options, fallback, key);
    }

    /** 按 keys 顺序取第一个非空白字符串选项（strip 后返回），都没有时返回 fallback。 */
    static String optionStringAny(Map<String, Object> options, String fallback, String... keys) {
        if (options != null) {
            for (String k : keys) {
                Object v = options.get(k);
                if (v instanceof String s && !s.isBlank()) return s.strip();
            }
        }
        return fallback;
    }

    static Object optionAny(Map<String, Object> options, String... keys) {
        if (options == null) return null;
        for (String k : keys) {
            Object v = options.get(k);
            if (v != null) return v;
        }
        return null;
    }

    /**
     * 把 extraBody 合并进目标 Map，但禁止覆盖受保护键（如 {@code messages}、{@code input}、{@code stream}）；值为 {@code
     * null} 表示移除该键。
     */
    static void mergeProtected(
            Map<String, Object> target, Map<String, Object> extra, String... protectedKeys) {
        if (extra == null || extra.isEmpty()) return;
        Set<String> blocked = new LinkedHashSet<>(Arrays.asList(protectedKeys));
        for (Map.Entry<String, Object> e : extra.entrySet()) {
            if (blocked.contains(e.getKey())) continue;
            if (e.getValue() == null) target.remove(e.getKey());
            else target.put(e.getKey(), e.getValue());
        }
    }

    /**
     * 先合并构造默认 {@code extraBody}，再合并单次 options 中的 {@code extraBody}/{@code extra-body}（受保护键不被覆盖）。
     */
    static void mergeExtraOption(
            Map<String, Object> target,
            Map<String, Object> defaults,
            Map<String, Object> options,
            String... protectedKeys) {
        mergeProtected(target, defaults, protectedKeys);
        Object extra = optionAny(options, "extraBody", "extra-body");
        if (extra instanceof Map<?, ?> m) {
            Map<String, Object> converted = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                converted.put(String.valueOf(e.getKey()), e.getValue());
            }
            mergeProtected(target, converted, protectedKeys);
        }
    }

    static String readErrorBody(InputStream in) {
        try (InputStream stream = in) {
            if (stream == null) return "";
            byte[] raw = stream.readNBytes(4096);
            return new String(raw, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            return "";
        }
    }

    static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // 关闭响应流的异常无需二次抛出
            }
        }
    }

    /**
     * 发起流式 HTTP 请求并处理统一前导：绑定取消时关流、检查订阅是否已终止、非 200 读取错误体并 {@code sub.fail}。 成功返回未关闭的响应体 {@link
     * InputStream}（调用方负责 try-with-resources）；失败或已取消返回 {@code null}。
     */
    static InputStream openCheckedStream(
            HttpClient client, HttpRequest request, PushSubscription<?> sub, String label)
            throws IOException, InterruptedException {
        HttpResponse<InputStream> response =
                client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        InputStream body = response.body();
        sub.bindCloser(() -> closeQuietly(body));
        if (sub.isTerminated()) {
            closeQuietly(body);
            return null;
        }
        if (response.statusCode() != 200) {
            String err = readErrorBody(body);
            sub.fail(
                    new IllegalStateException(
                            describeHttpError(label, response.statusCode(), err)));
            return null;
        }
        return new IdleTimeoutInputStream(body, STREAM_IDLE_TIMEOUT);
    }

    /** 从服务端错误响应（JSON 或文本）提取可读错误摘要，不包含任何请求鉴权头信息。 */
    static String describeHttpError(String label, int statusCode, String body) {
        String detail = body == null ? "" : body.strip();
        Map<String, Object> json = detail.isEmpty() ? null : Json.tryParseObject(detail);
        if (json != null) detail = formatEventError(json, detail);
        if (detail.length() > 512) detail = detail.substring(0, 512) + "...";
        return label + " 返回 HTTP " + statusCode + (detail.isEmpty() ? "" : ": " + detail);
    }

    /** 从 JSON 错误对象提取 {@code [code] message}（兼容字符串/数字 code 与嵌套 error 对象），缺字段时回退 fallback。 */
    static String formatEventError(Map<String, Object> json, String fallback) {
        Map<String, Object> err = Json.asObject(json.get("error"));
        String msg = err != null ? Json.str(err.get("message"), null) : null;
        String code = err != null ? scalarString(err.get("code")) : null;
        if (msg == null) msg = Json.str(json.get("message"), null);
        if (msg == null) msg = Json.str(json.get("msg"), null);
        if (msg == null) msg = Json.str(json.get("error"), null);
        if (code == null) code = scalarString(json.get("code"));
        String text = msg != null ? msg : fallback;
        if (code != null && !code.isEmpty() && (msg != null || json.get("code") != null)) {
            return "[" + code + "] " + text;
        }
        return text;
    }

    /** 流内协议错误帧的统一描述（如 {@code DashScope TTS 错误 [InvalidParameter]: ...}），不伪造 HTTP 200 状态码。 */
    static String describeStreamError(String label, Map<String, Object> json, String fallback) {
        return label + " 错误: " + formatEventError(json, fallback);
    }

    /** 判断 JSON 顶层 {@code code} 是否表示业务错误（兼容字符串或数字；0/200/Success 视为成功，null/空串视为无 code）。 */
    static boolean isBusinessErrorCode(Object code) {
        if (code instanceof Number n) {
            int v = n.intValue();
            return v != 0 && v != 200;
        }
        if (code instanceof String cs) {
            String c = cs.strip();
            return !c.isEmpty()
                    && !"0".equals(c)
                    && !"200".equals(c)
                    && !"Success".equalsIgnoreCase(c);
        }
        return false;
    }

    private static String scalarString(Object v) {
        if (v instanceof String s) return s;
        return v != null && v instanceof Number ? String.valueOf(v) : null;
    }

    /** 组装标准 multipart/form-data 字节体（仅含文本字段 + 一个二进制文件字段）。 */
    static byte[] buildMultipart(
            String boundary,
            Map<String, String> fields,
            String fileField,
            String filename,
            String fileContentType,
            byte[] fileBytes)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String crlf = "\r\n";
        for (Map.Entry<String, String> e : fields.entrySet()) {
            if (e.getValue() == null) continue;
            out.write(("--" + boundary + crlf).getBytes(StandardCharsets.UTF_8));
            out.write(
                    ("Content-Disposition: form-data; name=\"" + e.getKey() + "\"" + crlf + crlf)
                            .getBytes(StandardCharsets.UTF_8));
            out.write(e.getValue().getBytes(StandardCharsets.UTF_8));
            out.write(crlf.getBytes(StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(
                ("Content-Disposition: form-data; name=\""
                                + fileField
                                + "\"; filename=\""
                                + filename
                                + "\""
                                + crlf
                                + "Content-Type: "
                                + fileContentType
                                + crlf
                                + crlf)
                        .getBytes(StandardCharsets.UTF_8));
        out.write(fileBytes);
        out.write((crlf + "--" + boundary + "--" + crlf).getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    static void cancelAll(Set<? extends PushSubscription<?>> sessions) {
        for (PushSubscription<?> s : new ArrayList<>(sessions)) s.cancel();
        sessions.clear();
    }

    /** 裸 PCM16 分块字节对齐器：缓存落单的奇数尾字节拼到下一块，保证每次输出均为完整 int16 采样（供重采样器安全处理）。 */
    static final class Pcm16Aligner {
        private int pendingByte = -1;

        byte[] feed(byte[] chunk) {
            if (chunk == null || chunk.length == 0) return new byte[0];
            if (pendingByte < 0) {
                if ((chunk.length & 1) == 0) return chunk;
                pendingByte = chunk[chunk.length - 1] & 0xFF;
                return Arrays.copyOf(chunk, chunk.length - 1);
            }
            int total = chunk.length + 1;
            int outLen = total & ~1;
            byte[] out = new byte[outLen];
            out[0] = (byte) pendingByte;
            System.arraycopy(chunk, 0, out, 1, outLen - 1);
            pendingByte = total > outLen ? chunk[chunk.length - 1] & 0xFF : -1;
            return out;
        }
    }

    @FunctionalInterface
    interface StreamBody {
        void run() throws Exception;
    }

    /**
     * 通用 {@link Flow.Subscription} 实现：保证 onComplete/onError 至多触发一次、取消后不再下发元素；
     * 终止或取消时统一执行所有绑定的资源清理器（可多次 bindCloser 叠加，不会互相覆盖）并中断工作线程。
     */
    static final class PushSubscription<T> implements Flow.Subscription {
        private final Flow.Subscriber<? super T> downstream;
        private final Set<PushSubscription<T>> registry;
        private final AtomicReference<Runnable> closer = new AtomicReference<>();
        private volatile Thread worker;
        private volatile boolean cancelled;
        private volatile boolean terminated;

        PushSubscription(Flow.Subscriber<? super T> downstream, Set<PushSubscription<T>> registry) {
            this.downstream = downstream;
            this.registry = registry;
            if (registry != null) registry.add(this);
        }

        void start(String threadName, StreamBody body) {
            Thread t =
                    newDaemonThread(
                            threadName,
                            () -> {
                                try {
                                    body.run();
                                } catch (Throwable e) {
                                    fail(e);
                                }
                            });
            worker = t;
            t.start();
        }

        void bindCloser(Runnable c) {
            boolean runNow = false;
            synchronized (this) {
                if (cancelled || terminated) {
                    runNow = true;
                } else {
                    Runnable prev = closer.get();
                    closer.set(
                            prev == null
                                    ? c
                                    : () -> {
                                        prev.run();
                                        c.run();
                                    });
                }
            }
            if (runNow) closeQuietly(c);
        }

        private static void closeQuietly(Runnable c) {
            try {
                c.run();
            } catch (Throwable ignored) {
                // 关闭/中止底层连接时的异常无需二次抛出
            }
        }

        boolean isCancelled() {
            return cancelled;
        }

        boolean isTerminated() {
            return cancelled || terminated;
        }

        void emit(T item) {
            if (cancelled || terminated) return;
            downstream.onNext(item);
        }

        void complete() {
            synchronized (this) {
                if (terminated || cancelled) return;
                terminated = true;
            }
            cleanup();
            downstream.onComplete();
        }

        void fail(Throwable t) {
            Throwable cause = t != null ? t : new IllegalStateException("未知流错误");
            synchronized (this) {
                if (terminated || cancelled) return;
                terminated = true;
            }
            cleanup();
            downstream.onError(cause);
        }

        private void cleanup() {
            if (registry != null) registry.remove(this);
            worker = null;
            Runnable c = closer.getAndSet(null);
            if (c != null) closeQuietly(c);
        }

        @Override
        public void request(long n) {
            // 推式网络流：由 TCP / WebSocket 缓冲自然反压
        }

        @Override
        public void cancel() {
            Thread w;
            synchronized (this) {
                if (terminated || cancelled) return;
                cancelled = true;
                w = worker;
            }
            cleanup();
            if (w != null && w != Thread.currentThread()) w.interrupt();
        }
    }
}
