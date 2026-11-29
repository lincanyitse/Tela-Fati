package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 基于 Microsoft Edge 朗读 TTS（edge-tts 协议）的流式实现。
 * WebSocket + SSML,音频输出为 MP3（audio-24khz-48kbitrate-mono-mp3）。
 * 协议与 Sec-MS-GEC v2 令牌逐位对齐 Python 端 rany2/edge-tts。
 *
 * <p>options 支持的键：{@code voice}、{@code rate}（如 {@code +10%}）、
 * {@code pitch}（如 {@code +2Hz}）、{@code volume}（如 {@code -20%}），
 * 缺省用构造参数。</p>
 */
public final class EdgeTtsEngine implements StreamingTtsEngine {

    private static final String WSS_URL =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
                    + "?TrustedClientToken=" + EdgeTtsToken.TRUSTED_CLIENT_TOKEN;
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
    /** 单条 SSML 的 UTF-8 字节上限，长文本分多条连接顺序合成 */
    private static final int MAX_CHUNK_BYTES = 4000;

    private final HttpClient httpClient;
    private final String voice;
    private final String rate;
    private final String pitch;
    private final String volume;
    private volatile boolean running = true;

    public EdgeTtsEngine(String voice) {
        this(voice, "+0%", "+0Hz", "+0%");
    }

    public EdgeTtsEngine(String voice, String rate, String pitch, String volume) {
        this.voice = Objects.requireNonNull(voice, "voice must not be null");
        this.rate = Objects.requireNonNull(rate, "rate must not be null");
        this.pitch = Objects.requireNonNull(pitch, "pitch must not be null");
        this.volume = Objects.requireNonNull(volume, "volume must not be null");
        this.httpClient = HttpClient.newHttpClient();
    }

    @Override
    public Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options) {
        Objects.requireNonNull(text, "text must not be null");
        String voice = option(options, "voice", this.voice);
        String rate = option(options, "rate", this.rate);
        String pitch = option(options, "pitch", this.pitch);
        String volume = option(options, "volume", this.volume);
        List<String> chunks = split(sanitize(text));
        return subscriber -> CompletableFuture.runAsync(() -> {
            for (String chunk : chunks) {
                Session session = new Session(subscriber, voice, rate, pitch, volume, chunk);
                try {
                    session.run();
                } catch (Throwable t) {
                    subscriber.onError(t);
                    return;
                }
                if (session.error.get() != null) {
                    subscriber.onError(session.error.get());
                    return;
                }
            }
            subscriber.onComplete();
        });
    }

    private static String option(Map<String, Object> options, String key, String fallback) {
        Object value = options == null ? null : options.get(key);
        return value instanceof String s && !s.isEmpty() ? s : fallback;
    }

    /** 过滤服务不支持的字符（0-8、11-12、14-31 → 空格），与 Python 端一致。 */
    private static String sanitize(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int code = c;
            boolean incompatible = (code >= 0 && code <= 8) || (code >= 11 && code <= 12)
                    || (code >= 14 && code <= 31);
            out.append(incompatible ? ' ' : c);
        }
        return out.toString();
    }

    /** 按 UTF-8 字节长度切分（优先在空格/换行处断句），单条不超过 MAX_CHUNK_BYTES。 */
    private static List<String> split(String text) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int currentBytes = 0;
        int lastBreakIndex = -1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int charBytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8).length;
            if (currentBytes + charBytes > MAX_CHUNK_BYTES && current.length() > 0) {
                int cut = lastBreakIndex >= 0 ? lastBreakIndex + 1 : current.length();
                chunks.add(current.substring(0, cut).strip());
                current.delete(0, cut);
                currentBytes = current.toString().getBytes(StandardCharsets.UTF_8).length;
                lastBreakIndex = -1;
                if (c == ' ' || c == '\n') {
                    continue;
                }
            }
            if (c == ' ' || c == '\n') {
                lastBreakIndex = current.length();
            }
            current.append(c);
            currentBytes += charBytes;
        }
        if (!current.isEmpty()) {
            chunks.add(current.toString().strip());
        }
        chunks.removeIf(String::isEmpty);
        return chunks;
    }

    private static String escapeXml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private final class Session implements WebSocket.Listener {

        private final Flow.Subscriber<? super byte[]> downstream;
        private final String voice;
        private final String rate;
        private final String pitch;
        private final String volume;
        private final String text;

        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicReference<Throwable> error = new AtomicReference<>();
        private final AtomicBoolean audioReceived = new AtomicBoolean(false);
        private volatile WebSocket webSocket;

        Session(Flow.Subscriber<? super byte[]> downstream, String voice, String rate,
                String pitch, String volume, String text) {
            this.downstream = downstream;
            this.voice = voice;
            this.rate = rate;
            this.pitch = pitch;
            this.volume = volume;
            this.text = text;
        }

        void run() throws InterruptedException {
            String connectionId = UUID.randomUUID().toString().replace("-", "");
            URI uri = URI.create(WSS_URL
                    + "&ConnectionId=" + connectionId
                    + "&Sec-MS-GEC=" + EdgeTtsToken.generateSecMsGec()
                    + "&Sec-MS-GEC-Version=" + SEC_MS_GEC_VERSION);

            CompletableFuture<WebSocket> future = httpClient.newWebSocketBuilder()
                    .header("Pragma", "no-cache")
                    .header("Cache-Control", "no-cache")
                    .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                    .header("User-Agent", USER_AGENT)
                    .header("Accept-Encoding", "gzip, deflate, br, zstd")
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Cookie", "muid=" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT))
                    .subprotocols("chat")
                    .buildAsync(uri, this);

            future.whenComplete((ws, throwable) -> {
                if (throwable != null) {
                    error.set(unwrap(throwable));
                    done.countDown();
                }
            });

            boolean finished = done.await(300, TimeUnit.SECONDS);
            if (webSocket != null) {
                webSocket.abort();
            }
            if (!finished) {
                throw new IllegalStateException("Edge TTS 连接超时（300s）");
            }
            if (error.get() != null) {
                return;
            }
            if (!audioReceived.get()) {
                throw new IllegalStateException("未收到音频，请检查 voice 参数: " + voice);
            }
        }

        private Throwable unwrap(Throwable t) {
            return t instanceof CompletionException && t.getCause() != null ? t.getCause() : t;
        }

        @Override
        public void onOpen(WebSocket ws) {
            this.webSocket = ws;
            ws.sendText(speechConfigMessage(), true)
                    .thenCompose(ignored -> ws.sendText(ssmlMessage(), true))
                    .thenAccept(ignored -> ws.request(1))
                    .exceptionally(throwable -> {
                        error.set(unwrap(throwable));
                        done.countDown();
                        return null;
                    });
        }

        private String speechConfigMessage() {
            return "X-Timestamp:" + TIMESTAMP.format(Instant.now()) + "\r\n"
                    + "Content-Type:application/json; charset=utf-8\r\n"
                    + "Path:speech.config\r\n\r\n"
                    + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{"
                    + "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\""
                    + "},"
                    + "\"outputFormat\":\"" + OUTPUT_FORMAT + "\""
                    + "}}}}\r\n";
        }

        private String ssmlMessage() {
            String requestId = UUID.randomUUID().toString().replace("-", "");
            String ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>"
                    + "<voice name='" + voice + "'>"
                    + "<prosody pitch='" + pitch + "' rate='" + rate + "' volume='" + volume + "'>"
                    + escapeXml(text)
                    + "</prosody>"
                    + "</voice>"
                    + "</speak>";
            return "X-RequestId:" + requestId + "\r\n"
                    + "Content-Type:application/ssml+xml\r\n"
                    + "X-Timestamp:" + TIMESTAMP.format(Instant.now()) + "Z\r\n"
                    + "Path:ssml\r\n\r\n"
                    + ssml;
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence message, boolean last) {
            String data = message.toString();
            int headerEnd = data.indexOf("\r\n\r\n");
            if (headerEnd > 0) {
                String headers = data.substring(0, headerEnd);
                String path = headerValue(headers, "Path");
                if ("turn.end".equals(path)) {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "");
                    done.countDown();
                }
            }
            ws.request(1);
            return null;
        }

        private String headerValue(String headers, String name) {
            for (String line : headers.split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                    return line.substring(colon + 1).trim();
                }
            }
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer buffer, boolean last) {
            byte[] raw = new byte[buffer.remaining()];
            buffer.get(raw);
            if (raw.length >= 2) {
                int headerLength = ((raw[0] & 0xFF) << 8) | (raw[1] & 0xFF);
                if (headerLength >= 2 && headerLength <= raw.length) {
                    String headers = new String(raw, 0, headerLength, StandardCharsets.UTF_8);
                    if ("audio".equals(headerValue(headers, "Path"))) {
                        String contentType = headerValue(headers, "Content-Type");
                        int dataLength = raw.length - headerLength - 2;
                        if (("audio/mpeg".equals(contentType) || contentType == null) && dataLength > 0) {
                            byte[] audio = new byte[dataLength];
                            System.arraycopy(raw, headerLength + 2, audio, 0, dataLength);
                            audioReceived.set(true);
                            downstream.onNext(audio);
                        }
                    }
                }
            }
            ws.request(1);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable throwable) {
            error.set(unwrap(throwable));
            done.countDown();
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            done.countDown();
            return null;
        }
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
