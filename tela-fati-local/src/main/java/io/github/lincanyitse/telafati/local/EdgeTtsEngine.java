package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Microsoft Edge 朗读 TTS（edge-tts 协议）：WebSocket + SSML，输出 MP3（audio-24khz-48kbitrate-mono-mp3）。 与
 * Python edge-tts 的 Sec-MS-GEC v2 令牌算法对齐。相比原版支持 {@code Subscription.cancel()} 立即断开 WebSocket。
 *
 * <p>若消费方需要 PCM16（如实时服务端 / 扬声器播放），配合 {@link PcmTtsEngine} 包装即可。
 */
public final class EdgeTtsEngine implements StreamingTtsEngine {

    private static final String WSS_URL =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
                    + "?TrustedClientToken="
                    + EdgeTtsToken.TRUSTED_CLIENT_TOKEN;
    private static final String SEC_MS_GEC_VERSION = "2-143.0.3650.75";
    private static final String OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
                    + " (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0";
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern(
                            "EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'",
                            Locale.ENGLISH)
                    .withZone(ZoneOffset.UTC);
    private static final int MAX_CHUNK_BYTES = 4000;

    private final HttpClient httpClient;
    private final String voice;
    private final String rate;
    private final String pitch;
    private final String volume;
    private volatile boolean running = true;

    /**
     * 创建 Edge TTS 引擎（默认语速/音调/音量均为中性值）。
     *
     * @param voice 语音名（如 {@code "zh-CN-XiaoxiaoNeural"}）
     */
    public EdgeTtsEngine(String voice) {
        this(voice, "+0%", "+0Hz", "+0%");
    }

    /**
     * 创建 Edge TTS 引擎。
     *
     * @param voice 语音名（如 {@code "zh-CN-XiaoxiaoNeural"}）
     * @param rate 语速，SSML prosody 格式（如 {@code "+0%"}、{@code "-10%"}）
     * @param pitch 音调，SSML prosody 格式（如 {@code "+0Hz"}、{@code "+50Hz"}）
     * @param volume 音量，SSML prosody 格式（如 {@code "+0%"}、{@code "-20%"}）
     */
    public EdgeTtsEngine(String voice, String rate, String pitch, String volume) {
        this.voice = Objects.requireNonNull(voice, "voice");
        this.rate = Objects.requireNonNull(rate, "rate");
        this.pitch = Objects.requireNonNull(pitch, "pitch");
        this.volume = Objects.requireNonNull(volume, "volume");
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    }

    /**
     * 创建 Edge TTS 引擎（自定义 HttpClient，便于配置代理、超时等）。
     *
     * @param httpClient 自定义 HTTP 客户端
     * @param voice 语音名
     * @param rate 语速（{@code "+0%"} 格式）
     * @param pitch 音调（{@code "+0Hz"} 格式）
     * @param volume 音量（{@code "+0%"} 格式）
     */
    public EdgeTtsEngine(
            HttpClient httpClient, String voice, String rate, String pitch, String volume) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.voice = Objects.requireNonNull(voice, "voice");
        this.rate = Objects.requireNonNull(rate, "rate");
        this.pitch = Objects.requireNonNull(pitch, "pitch");
        this.volume = Objects.requireNonNull(volume, "volume");
    }

    /**
     * 合成语音：文本清洗后按 4000 字节切块，逐块建立 WebSocket 会话，输出 24kHz 单声道 MP3 字节流。
     *
     * <p>options 可选覆盖键：{@code "voice"}、{@code "rate"}、{@code "pitch"}、{@code "volume"}（字符串，缺省用构造值）。
     * 下游调用 {@code Subscription.cancel()} 会立即 abort 当前 WebSocket 中止合成。
     *
     * @param text 要合成的文本
     * @param options 可选参数覆盖（可为 {@code null}）
     * @return MP3 字节流发布者
     */
    @Override
    public Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options) {
        Objects.requireNonNull(text, "text");
        String v = option(options, "voice", voice);
        String r = option(options, "rate", rate);
        String p = option(options, "pitch", pitch);
        String vol = option(options, "volume", volume);
        List<String> chunks = split(sanitize(text));
        return subscriber -> {
            StreamState state = new StreamState(subscriber, v, r, p, vol, chunks);
            subscriber.onSubscribe(state);
            if (state.cancelled) return;
            Thread t = new Thread(state::runAll, "tela-edge-tts");
            t.setDaemon(true);
            t.start();
        };
    }

    private final class StreamState implements Flow.Subscription {
        private final Flow.Subscriber<? super byte[]> downstream;
        private final String voice, rate, pitch, volume;
        private final List<String> chunks;
        private volatile boolean cancelled;
        private volatile WebSocket currentWs;

        StreamState(
                Flow.Subscriber<? super byte[]> downstream,
                String v,
                String r,
                String p,
                String vol,
                List<String> chunks) {
            this.downstream = downstream;
            this.voice = v;
            this.rate = r;
            this.pitch = p;
            this.volume = vol;
            this.chunks = chunks;
        }

        void runAll() {
            try {
                for (String chunk : chunks) {
                    if (cancelled || !running) return;
                    if (chunk.isEmpty()) continue;
                    Session session = new Session(chunk);
                    session.run();
                    if (session.error.get() != null) {
                        if (!cancelled) downstream.onError(session.error.get());
                        return;
                    }
                }
                if (!cancelled) downstream.onComplete();
            } catch (Throwable t) {
                if (!cancelled) downstream.onError(t);
            }
        }

        @Override
        public void request(long n) {}

        @Override
        public void cancel() {
            cancelled = true;
            WebSocket ws = currentWs;
            if (ws != null) ws.abort();
        }

        private final class Session implements WebSocket.Listener {
            private final String text;
            private final CountDownLatch done = new CountDownLatch(1);
            private final AtomicReference<Throwable> error = new AtomicReference<>();
            private final AtomicBoolean audioReceived = new AtomicBoolean(false);
            private volatile WebSocket ws;

            Session(String text) {
                this.text = text;
            }

            void run() throws InterruptedException {
                String connectionId = UUID.randomUUID().toString().replace("-", "");
                URI uri =
                        URI.create(
                                WSS_URL
                                        + "&ConnectionId="
                                        + connectionId
                                        + "&Sec-MS-GEC="
                                        + EdgeTtsToken.generateSecMsGec()
                                        + "&Sec-MS-GEC-Version="
                                        + SEC_MS_GEC_VERSION);

                httpClient
                        .newWebSocketBuilder()
                        .header("Pragma", "no-cache")
                        .header("Cache-Control", "no-cache")
                        .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                        .header("User-Agent", USER_AGENT)
                        .header("Accept-Encoding", "gzip, deflate, br, zstd")
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .header(
                                "Cookie",
                                "muid="
                                        + UUID.randomUUID()
                                                .toString()
                                                .replace("-", "")
                                                .toUpperCase(Locale.ROOT))
                        .subprotocols("chat")
                        .buildAsync(uri, this)
                        .whenComplete((w, throwable) -> {
                            if (throwable != null) {
                                error.set(unwrap(throwable));
                                done.countDown();
                            }
                        });

                boolean finished = done.await(300, TimeUnit.SECONDS);
                currentWs = null;
                if (ws != null) ws.abort();
                if (cancelled) return;
                if (!finished) {
                    error.set(new IllegalStateException("Edge TTS 连接超时（300s）"));
                    return;
                }
                if (error.get() == null && !audioReceived.get()) {
                    error.set(new IllegalStateException("未收到音频，请检查 voice 参数: " + voice));
                }
            }

            @Override
            public void onOpen(WebSocket webSocket) {
                this.ws = webSocket;
                currentWs = webSocket;
                if (cancelled) {
                    webSocket.abort();
                    return;
                }
                webSocket
                        .sendText(speechConfigMessage(), true)
                        .thenCompose(ignored -> webSocket.sendText(ssmlMessageFor(text), true))
                        .thenAccept(ignored -> webSocket.request(1))
                        .exceptionally(throwable -> {
                            error.set(unwrap(throwable));
                            done.countDown();
                            return null;
                        });
            }

            @Override
            public CompletionStage<?> onText(
                    WebSocket webSocket, CharSequence message, boolean last) {
                String data = message.toString();
                int headerEnd = data.indexOf("\r\n\r\n");
                if (headerEnd > 0) {
                    String path = headerValue(data.substring(0, headerEnd), "Path");
                    if ("turn.end".equals(path)) {
                        webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "");
                        done.countDown();
                    }
                }
                if (!cancelled) webSocket.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onBinary(
                    WebSocket webSocket, ByteBuffer buffer, boolean last) {
                byte[] raw = new byte[buffer.remaining()];
                buffer.get(raw);
                if (!cancelled && raw.length >= 2) {
                    int headerLength = ((raw[0] & 0xFF) << 8) | (raw[1] & 0xFF);
                    if (headerLength >= 2 && headerLength <= raw.length - 2) {
                        String headers = new String(raw, 0, headerLength, StandardCharsets.UTF_8);
                        if ("audio".equals(headerValue(headers, "Path"))) {
                            String contentType = headerValue(headers, "Content-Type");
                            int dataLength = raw.length - headerLength - 2;
                            if (("audio/mpeg".equals(contentType) || contentType == null)
                                    && dataLength > 0) {
                                byte[] audio = new byte[dataLength];
                                System.arraycopy(raw, headerLength + 2, audio, 0, dataLength);
                                audioReceived.set(true);
                                downstream.onNext(audio);
                            }
                        }
                    }
                }
                if (!cancelled) webSocket.request(1);
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable throwable) {
                error.set(unwrap(throwable));
                done.countDown();
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                done.countDown();
                return null;
            }
        }
    }

    private static Throwable unwrap(Throwable t) {
        return t instanceof CompletionException && t.getCause() != null ? t.getCause() : t;
    }

    private static String option(Map<String, Object> options, String key, String fallback) {
        Object value = options == null ? null : options.get(key);
        return value instanceof String s && !s.isEmpty() ? s : fallback;
    }

    static String sanitize(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int code = c;
            boolean incompatible =
                    (code <= 8) || (code >= 11 && code <= 12) || (code >= 14 && code <= 31);
            out.append(incompatible ? ' ' : c);
        }
        return out.toString();
    }

    static List<String> split(String text) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int currentBytes = 0;
        int lastBreakIndex = -1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int charBytes = singleCharUtf8Length(c);
            if (currentBytes + charBytes > MAX_CHUNK_BYTES && current.length() > 0) {
                int cut = lastBreakIndex >= 0 ? lastBreakIndex + 1 : current.length();
                chunks.add(current.substring(0, cut).strip());
                current.delete(0, cut);
                currentBytes = 0;
                for (int j = 0; j < current.length(); j++) {
                    currentBytes += singleCharUtf8Length(current.charAt(j));
                }
                lastBreakIndex = -1;
                if (c == ' ' || c == '\n') continue;
            }
            if (c == ' ' || c == '\n') lastBreakIndex = current.length();
            current.append(c);
            currentBytes += charBytes;
        }
        if (current.length() > 0) chunks.add(current.toString().strip());
        chunks.removeIf(String::isEmpty);
        return chunks;
    }

    private static int singleCharUtf8Length(char c) {
        if (c < 0x80) return 1;
        if (c < 0x800) return 2;
        // Java UTF-8 编码器会把孤立代理项替换为单字节 '?'，与原 String.valueOf(c).getBytes 语义一致
        return Character.isSurrogate(c) ? 1 : 3;
    }

    private static String ssmlEscape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private String speechConfigMessage() {
        return "X-Timestamp:"
                + TIMESTAMP.format(Instant.now())
                + "\r\n"
                + "Content-Type:application/json; charset=utf-8\r\n"
                + "Path:speech.config\r\n\r\n"
                + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{"
                + "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"},"
                + "\"outputFormat\":\""
                + OUTPUT_FORMAT
                + "\"}}}}\r\n";
    }

    private String ssmlMessageFor(String text) {
        String requestId = UUID.randomUUID().toString().replace("-", "");
        String ssml =
                "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>"
                        + "<voice name='"
                        + voice
                        + "'><prosody pitch='"
                        + pitch
                        + "' rate='"
                        + rate
                        + "' volume='"
                        + volume
                        + "'>"
                        + ssmlEscape(text)
                        + "</prosody></voice></speak>";
        return "X-RequestId:"
                + requestId
                + "\r\n"
                + "Content-Type:application/ssml+xml\r\n"
                + "X-Timestamp:"
                + TIMESTAMP.format(Instant.now())
                + "Z\r\n"
                + "Path:ssml\r\n\r\n"
                + ssml;
    }

    private String headerValue(String headers, String name) {
        int start = 0;
        while (start <= headers.length()) {
            int nl = headers.indexOf("\r\n", start);
            String line = nl < 0 ? headers.substring(start) : headers.substring(start, nl);
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
            if (nl < 0) break;
            start = nl + 2;
        }
        return null;
    }

    @Override
    public String outputEncoding() {
        return "mp3";
    }

    @Override
    public int outputSampleRate() {
        return 24000;
    }

    @Override
    public String name() {
        return "edge-tts";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        running = false;
    }
}
