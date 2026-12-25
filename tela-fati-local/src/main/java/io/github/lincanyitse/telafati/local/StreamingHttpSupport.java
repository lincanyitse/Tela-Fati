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
import java.net.http.HttpTimeoutException;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** 云端 HTTP/SSE/WebSocket 引擎共享的协议小工具与订阅生命周期控制（包级私有，不暴露到模块外）。 */
final class StreamingHttpSupport {

    private static final Duration STREAM_IDLE_TIMEOUT = Duration.ofSeconds(60);

    private static final long CANCEL_POLL_INTERVAL_MS = 100;

    private static final Map<Duration, HttpClient> SHARED_CLIENTS = new ConcurrentHashMap<>();

    private static final ScheduledExecutorService CANCEL_SCHEDULER =
            Executors.newScheduledThreadPool(
                    2,
                    r -> {
                        Thread t = new Thread(r, "tela-http-cancel-scheduler");
                        t.setDaemon(true);
                        return t;
                    });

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
     * 把 Ollama 根地址归一化为原生 {@code /api/embed} 地址：支持裸地址（{@code http://localhost:11434}）、带 {@code
     * /v1}、带 {@code /api} 或已含完整 {@code /api/embed} 的地址。
     */
    static URI resolveOllamaEmbedEndpoint(String baseUrl) {
        String b = stripTrailingSlash(baseUrl.strip());
        if (b.endsWith("/api/embed")) return URI.create(b);
        String rest = b;
        if (rest.endsWith("/v1")) rest = rest.substring(0, rest.length() - 3);
        rest = stripTrailingSlash(rest);
        if (rest.endsWith("/api")) return URI.create(rest + "/embed");
        return URI.create(rest + "/api/embed");
    }

    /** 绑定「取消/终止时 abort 当前 WebSocket」的 closer：connect 前先注册，connect 返回后由调用方 {@code ref.set(ws)}。 */
    static void bindWsAbort(PushSubscription<?> sub, AtomicReference<WebSocket> ref) {
        sub.bindCloser(() -> {
            WebSocket ws = ref.getAndSet(null);
            if (ws != null) ws.abort();
        });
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
     * 发起流式 HTTP 请求并处理统一前导：绑定取消时取消在途 exchange 并关流（含空闲超时看门狗）、检查订阅是否已终止、非 200 读取错误体并 {@code
     * sub.fail}。成功返回未关闭的响应体包装流（调用方负责 try-with-resources）；失败或已取消返回 {@code null}。
     */
    static InputStream openCheckedStream(
            HttpClient client, HttpRequest request, PushSubscription<?> sub, String label)
            throws IOException, InterruptedException {
        // 阻塞式 send 在等响应头阶段不响应线程中断；改 sendAsync 并在 get 之前绑定 closer，保证 headers 阶段 cancel 也能立即中止底层连接。
        CompletableFuture<HttpResponse<InputStream>> future =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        AtomicReference<InputStream> wrappedRef = new AtomicReference<>();
        sub.bindCloser(() -> {
            future.cancel(true);
            closeQuietly(wrappedRef.getAndSet(null));
        });

        HttpResponse<InputStream> response;
        try {
            response = future.get();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        } catch (CancellationException e) {
            future.cancel(true);
            if (sub.isTerminated()) return null;
            sub.fail(new IllegalStateException(label + " 请求已取消", e));
            return null;
        } catch (ExecutionException e) {
            future.cancel(true);
            Throwable cause = WsClientSupport.unwrap(e);
            if (sub.isTerminated()) return null;
            if (cause instanceof IOException ioe) throw ioe;
            if (cause instanceof RuntimeException re) throw re;
            throw new IOException(cause);
        }

        InputStream raw = response.body();
        IdleTimeoutInputStream wrapped = new IdleTimeoutInputStream(raw, STREAM_IDLE_TIMEOUT);
        wrappedRef.set(wrapped);
        if (sub.isTerminated()) {
            closeQuietly(wrapped);
            return null;
        }
        if (response.statusCode() != 200) {
            String err = readErrorBody(wrapped);
            closeQuietly(wrapped);
            sub.fail(
                    new IllegalStateException(
                            describeHttpError(label, response.statusCode(), err)));
            return null;
        }
        return wrapped;
    }

    /** 供可取消重载返回的最小响应结构（访问器与 {@link HttpResponse} 对齐）。 */
    record StringResponse(int statusCode, String body) {}

    /**
     * 发送可取消的非流式字符串 HTTP 请求：超时到期或外部 {@code cancelled} 信号为 true 时取消 {@code sendAsync} future 并显式关闭
     * 响应体流，确保无论处于等响应头还是读响应体阶段都立即断开底层连接（单纯 future.cancel 在部分 JDK 时序下不会立刻关 socket）。 错误信息不拼接鉴权信息。
     */
    static StringResponse sendCancellableString(
            HttpClient client,
            HttpRequest request,
            Duration timeout,
            BooleanSupplier cancelled,
            String label) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout 必须为正");
        }
        long timeoutMs = Math.max(1L, timeout.toMillis());
        if (pollCancelled(cancelled)) {
            throw new IllegalStateException(label + " 请求已取消");
        }

        AtomicBoolean timedOut = new AtomicBoolean();
        AtomicBoolean externalCancelled = new AtomicBoolean();
        AtomicBoolean finished = new AtomicBoolean();
        AtomicReference<InputStream> bodyRef = new AtomicReference<>();
        CompletableFuture<HttpResponse<InputStream>> future =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        future.whenComplete((resp, err) -> {
            if (resp != null && resp.body() != null) {
                InputStream b = resp.body();
                bodyRef.set(b);
                if (timedOut.get() || externalCancelled.get() || finished.get()) {
                    closeQuietly(b);
                }
            }
        });
        ScheduledFuture<?> timeoutFuture =
                CANCEL_SCHEDULER.schedule(
                        () -> {
                            timedOut.set(true);
                            future.cancel(true);
                            closeQuietly(bodyRef.get());
                        },
                        timeoutMs,
                        TimeUnit.MILLISECONDS);
        AtomicReference<ScheduledFuture<?>> pollRef = new AtomicReference<>();
        if (cancelled != null) {
            pollRef.set(
                    CANCEL_SCHEDULER.scheduleWithFixedDelay(
                            () -> {
                                if (finished.get()) return;
                                if (pollCancelled(cancelled)) {
                                    externalCancelled.set(true);
                                    future.cancel(true);
                                    closeQuietly(bodyRef.get());
                                }
                            },
                            CANCEL_POLL_INTERVAL_MS,
                            CANCEL_POLL_INTERVAL_MS,
                            TimeUnit.MILLISECONDS));
        }

        try {
            HttpResponse<InputStream> response = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (externalCancelled.get()) {
                throw new IllegalStateException(label + " 请求已取消");
            }
            if (timedOut.get()) {
                throw new IllegalStateException(label + " 请求超时（超过 " + timeoutMs + "ms）");
            }
            byte[] bytes;
            try (InputStream in = response.body()) {
                bodyRef.set(in);
                bytes = in.readAllBytes();
            } catch (IOException e) {
                if (externalCancelled.get()) {
                    throw new IllegalStateException(label + " 请求已取消", e);
                }
                if (timedOut.get() || hasTimeoutCause(e)) {
                    throw new IllegalStateException(label + " 请求超时（超过 " + timeoutMs + "ms）", e);
                }
                throw new IllegalStateException(label + " 网络请求失败: " + e.getMessage(), e);
            }
            if (externalCancelled.get()) {
                throw new IllegalStateException(label + " 请求已取消");
            }
            if (timedOut.get()) {
                throw new IllegalStateException(label + " 请求超时（超过 " + timeoutMs + "ms）");
            }
            return new StringResponse(
                    response.statusCode(), new String(bytes, StandardCharsets.UTF_8));
        } catch (TimeoutException e) {
            timedOut.set(true);
            future.cancel(true);
            throw new IllegalStateException(label + " 请求超时（超过 " + timeoutMs + "ms）", e);
        } catch (CancellationException e) {
            future.cancel(true);
            if (!externalCancelled.get() && timedOut.get()) {
                throw new IllegalStateException(label + " 请求超时（超过 " + timeoutMs + "ms）", e);
            }
            throw new IllegalStateException(label + " 请求已取消", e);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException(label + " 请求被中断", e);
        } catch (ExecutionException e) {
            future.cancel(true);
            Throwable root = WsClientSupport.unwrap(e);
            if (externalCancelled.get()) {
                throw new IllegalStateException(label + " 请求已取消", root);
            }
            if (timedOut.get() || hasTimeoutCause(root)) {
                throw new IllegalStateException(label + " 请求超时（超过 " + timeoutMs + "ms）", root);
            }
            throw new IllegalStateException(label + " 网络请求失败: " + root.getMessage(), root);
        } finally {
            finished.set(true);
            timeoutFuture.cancel(false);
            ScheduledFuture<?> pollTask = pollRef.getAndSet(null);
            if (pollTask != null) pollTask.cancel(false);
            closeQuietly(bodyRef.get());
        }
    }

    private static boolean hasTimeoutCause(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof HttpTimeoutException) return true;
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean pollCancelled(BooleanSupplier cancelled) {
        if (cancelled == null) return false;
        try {
            return cancelled.getAsBoolean();
        } catch (RuntimeException ignored) {
            // 调用方取消探针异常不应杀死后台调度线程；本次忽略，下次轮询重试
            return false;
        }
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
