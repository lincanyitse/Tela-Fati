package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.local.SseEventReader.SseEvent;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.Pcm16Aligner;
import io.github.lincanyitse.telafati.local.StreamingHttpSupport.PushSubscription;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;

/**
 * 火山引擎豆包语音合成 V3 单向 HTTP SSE 客户端（{@code /api/v3/tts/unidirectional/sse}，纯 JDK HttpClient + 自研 {@link
 * Json} 实现）。
 *
 * <p>鉴权支持两种官方模式（按配置自动选择）：
 *
 * <ul>
 *   <li>新版控制台：配置 {@code api-key} -&gt; 发送 {@code X-Api-Key}；
 *   <li>旧版控制台：同时配置 {@code app-id} 与 {@code access-key} -&gt; 发送 {@code X-Api-App-Id}、{@code
 *       X-Api-Access-Key}。
 * </ul>
 *
 * <p>公共头包含 {@code X-Api-Resource-Id}（默认 {@code seed-tts-2.0}）与每次请求唯一的 {@code X-Api-Request-Id}。 SSE
 * 事件帧约定： {@code 352} 音频帧（{@code code:0}、{@code data} 为 Base64 音频）直接下发；{@code 351} 字幕帧（{@code
 * data:null}）忽略； {@code 152} / {@code code:20000000} 正常结束；{@code 153} 或其它非零 {@code code} 报错并只触发一次
 * {@code onError}。
 */
public final class VolcengineTtsEngine implements StreamingTtsEngine {

    /** 官方默认 SSE 端点完整 URL。 */
    public static final String DEFAULT_ENDPOINT =
            "https://openspeech.bytedance.com/api/v3/tts/unidirectional/sse";

    /** 默认资源 ID（豆包语音合成大模型 2.0）。 */
    public static final String DEFAULT_RESOURCE_ID = "seed-tts-2.0";

    /** 默认音色（TTS 2.0 通用女声，可在控制台换成账号已开通音色）。 */
    public static final String DEFAULT_SPEAKER = "zh_female_vv_uranus_bigtts";

    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(2);

    private final HttpClient httpClient;
    private final URI endpoint;
    private final String apiKey;
    private final String appId;
    private final String accessKey;
    private final String resourceId;
    private final String speaker;
    private final String format;
    private final int sampleRate;
    private final String voiceInstruction;
    private final String emotion;
    private final Double speedRatio;
    private final String reqModel;
    private final Map<String, Object> extraBody;
    private final Duration requestTimeout;
    private final Set<PushSubscription<byte[]>> activeSessions = ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    /**
     * 创建火山 TTS V3 HTTP SSE 引擎（新版 {@code X-Api-Key} 鉴权、默认 {@code mp3}/24kHz 输出）。
     *
     * @param apiKey 火山语音新版控制台 API Key
     * @param resourceId 资源 ID（null 用 {@link #DEFAULT_RESOURCE_ID}）
     * @param speaker 音色 speaker ID（null 用 {@link #DEFAULT_SPEAKER}）
     */
    public VolcengineTtsEngine(String apiKey, String resourceId, String speaker) {
        this(
                DEFAULT_ENDPOINT,
                apiKey,
                null,
                null,
                resourceId,
                speaker,
                "mp3",
                24000,
                null,
                null,
                null,
                null,
                Map.of(),
                StreamingHttpSupport.newHttpClient(null),
                DEFAULT_TIMEOUT);
    }

    /**
     * 创建火山 TTS V3 HTTP SSE 引擎（完整参数）。
     *
     * @param baseUrl SSE 完整 URL（或以 {@code /api/v3/tts/unidirectional/sse} 结尾的地址）
     * @param apiKey 新版 API Key（可空，与旧版双凭据二选一）
     * @param appId 旧版 App ID（与 {@code accessKey} 一起使用）
     * @param accessKey 旧版 Access Key
     * @param resourceId 资源 ID（默认 {@code seed-tts-2.0}）
     * @param speaker 默认音色
     * @param format 音频格式：{@code "mp3"}（默认，推荐流式）或 {@code "pcm"}（裸 PCM16）
     * @param sampleRate 音频采样率（默认 24000）
     * @param voiceInstruction 自然语言语气/风格指令（对应官方 {@code voice_instruction}，可空）
     * @param emotion 情感标签（仅多情感音色支持，可空）
     * @param speedRatio 语速倍率（如 {@code 1.0}，null 不发送）
     * @param reqModel 复刻音色或特殊模型 ID（对应 {@code req_params.model}，可空）
     * @param extraBody 合并进 {@code req_params} 的额外参数（不覆盖 {@code text}/{@code speaker}/{@code
     *     audio_params}）
     * @param httpClient HTTP 客户端
     * @param requestTimeout 单次请求超时
     */
    public VolcengineTtsEngine(
            String baseUrl,
            String apiKey,
            String appId,
            String accessKey,
            String resourceId,
            String speaker,
            String format,
            int sampleRate,
            String voiceInstruction,
            String emotion,
            Double speedRatio,
            String reqModel,
            Map<String, Object> extraBody,
            HttpClient httpClient,
            Duration requestTimeout) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.apiKey = StreamingHttpSupport.blankToNull(apiKey);
        this.appId = StreamingHttpSupport.blankToNull(appId);
        this.accessKey = StreamingHttpSupport.blankToNull(accessKey);
        if (this.apiKey == null && (this.appId == null || this.accessKey == null)) {
            throw new IllegalArgumentException(
                    "火山 TTS 需要鉴权凭据：请配置 api-key（新版推荐），或同时配置 app-id 与 access-key（旧版）");
        }
        this.resourceId = StreamingHttpSupport.nonBlankOr(resourceId, DEFAULT_RESOURCE_ID);
        this.speaker = StreamingHttpSupport.nonBlankOr(speaker, DEFAULT_SPEAKER);
        String fmt = StreamingHttpSupport.nonBlankOr(format, "mp3").toLowerCase(Locale.ROOT);
        if (!"mp3".equals(fmt) && !"pcm".equals(fmt)) {
            throw new IllegalArgumentException("火山 TTS audio format 建议为 mp3 或 pcm，当前为: " + format);
        }
        this.format = fmt;
        this.sampleRate = sampleRate > 0 ? sampleRate : 24000;
        this.voiceInstruction = StreamingHttpSupport.blankToNull(voiceInstruction);
        this.emotion = StreamingHttpSupport.blankToNull(emotion);
        this.speedRatio = speedRatio;
        this.reqModel = StreamingHttpSupport.blankToNull(reqModel);
        this.extraBody = extraBody == null ? Map.of() : new LinkedHashMap<>(extraBody);
        this.requestTimeout = requestTimeout != null ? requestTimeout : DEFAULT_TIMEOUT;
        String b = StreamingHttpSupport.stripTrailingSlash(baseUrl.strip());
        this.endpoint =
                b.endsWith("/sse")
                        ? URI.create(b)
                        : URI.create(b + "/api/v3/tts/unidirectional/sse");
    }

    @Override
    public Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options) {
        Objects.requireNonNull(text, "text");
        HttpRequest request = buildRequest(text, options);
        return subscriber -> {
            PushSubscription<byte[]> sub = new PushSubscription<>(subscriber, activeSessions);
            subscriber.onSubscribe(sub);
            if (sub.isCancelled()) return;
            if (!running) {
                sub.fail(new IllegalStateException(name() + " 已关闭"));
                return;
            }
            sub.start("tela-volc-tts", () -> runStream(sub, request, text));
        };
    }

    private HttpRequest buildRequest(String text, Map<String, Object> options) {
        String effSpeaker = StreamingHttpSupport.optionString(options, "speaker", speaker);
        String effInstr =
                StreamingHttpSupport.optionStringAny(
                        options, voiceInstruction, "voice_instruction", "voiceInstruction");
        String effEmotion = StreamingHttpSupport.optionString(options, "emotion", emotion);
        Object srOpt = StreamingHttpSupport.optionAny(options, "speed_ratio", "speedRatio");
        Double effSpeed = srOpt instanceof Number n ? n.doubleValue() : speedRatio;
        String effModel =
                StreamingHttpSupport.optionStringAny(options, reqModel, "req_model", "reqModel");

        Map<String, Object> audioParams = new LinkedHashMap<>();
        audioParams.put("format", format);
        audioParams.put("sample_rate", sampleRate);

        Map<String, Object> reqParams = new LinkedHashMap<>();
        reqParams.put("text", text);
        reqParams.put("speaker", effSpeaker);
        reqParams.put("audio_params", audioParams);
        if (effSpeed != null) reqParams.put("speed_ratio", effSpeed);
        if (effInstr != null) reqParams.put("voice_instruction", effInstr);
        if (effEmotion != null) reqParams.put("emotion", effEmotion);
        if (effModel != null) reqParams.put("model", effModel);
        StreamingHttpSupport.mergeProtected(
                reqParams, extraBody, "text", "speaker", "audio_params");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("user", Map.of("uid", "telafati"));
        payload.put("namespace", "BidirectionalTTS");
        payload.put("req_params", reqParams);

        HttpRequest.Builder b =
                HttpRequest.newBuilder()
                        .uri(endpoint)
                        .timeout(requestTimeout)
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .header("X-Api-Resource-Id", resourceId)
                        .header("X-Api-Request-Id", UUID.randomUUID().toString())
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        Json.stringify(payload), StandardCharsets.UTF_8));
        if (apiKey != null) {
            b.header("X-Api-Key", apiKey);
        } else {
            b.header("X-Api-App-Id", appId).header("X-Api-Access-Key", accessKey);
        }
        return b.build();
    }

    private void runStream(PushSubscription<byte[]> sub, HttpRequest request, String text)
            throws Exception {
        InputStream body =
                StreamingHttpSupport.openCheckedStream(httpClient, request, sub, "火山 TTS");
        if (body == null) return;

        boolean pcmMode = "pcm".equals(format);
        Pcm16Aligner aligner = new Pcm16Aligner();
        boolean receivedAudio = false;
        boolean normalFinish = false;
        try (body) {
            SseEventReader reader = new SseEventReader(body);
            SseEvent event;
            while (!sub.isCancelled() && (event = reader.next()) != null) {
                String data = event.data().strip();
                if (data.isEmpty()) continue;
                Map<String, Object> json = Json.tryParseObject(data);
                if (json == null) continue;
                String evName = event.event();
                int code = json.get("code") instanceof Number n ? n.intValue() : -1;

                if (code == 20000000 || "152".equals(evName)) {
                    normalFinish = true;
                    break;
                }
                if ("153".equals(evName) || (code != 0 && code != -1)) {
                    String msg = Json.str(json.get("message"), Json.str(json.get("msg"), ""));
                    sub.fail(
                            new IllegalStateException(
                                    "火山 TTS 错误 (event=" + evName + ", code=" + code + "): " + msg));
                    return;
                }
                if (code == 0 || "352".equals(evName)) {
                    Object audioObj = json.get("data");
                    if (audioObj instanceof String b64 && !b64.isEmpty()) {
                        byte[] audio = Base64.getDecoder().decode(b64);
                        byte[] out = pcmMode ? aligner.feed(audio) : audio;
                        if (out.length > 0) {
                            receivedAudio = true;
                            sub.emit(out);
                        }
                    }
                }
            }
        }
        if (sub.isCancelled()) return;
        if (!normalFinish && !receivedAudio && !text.isBlank()) {
            sub.fail(new IllegalStateException("火山 TTS 流提前结束且未收到音频数据"));
            return;
        }
        if (!receivedAudio && !text.isBlank()) {
            sub.fail(new IllegalStateException("火山 TTS 未返回任何音频数据（请检查 resource-id 与 speaker 是否匹配）"));
            return;
        }
        sub.complete();
    }

    @Override
    public String outputEncoding() {
        return "pcm".equals(format) ? "pcm16" : "mp3";
    }

    @Override
    public int outputSampleRate() {
        return sampleRate;
    }

    @Override
    public String name() {
        return "volcengine-tts";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        running = false;
        StreamingHttpSupport.cancelAll(activeSessions);
    }
}
