package io.github.lincanyitse.telafati.starter.xiaozhi;

import io.github.lincanyitse.telafati.json.Json;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * xiaozhi-esp32 WebSocket 协议编解码（依据官方 docs/websocket.md，支持 v1/v2/v3 二进制帧，JSON 消息纯函数处理）。 未知消息宽容返回
 * {@link DeviceEvent.Unknown}。
 */
public final class XiaozhiProtocol {

    private XiaozhiProtocol() {}

    /**
     * 设备事件（上行 JSON 解析结果）。
     *
     * <ul>
     *   <li>{@link Hello} — {@code hello}（连接握手，协商音频参数）
     *   <li>{@link Listen} — {@code listen}（manual/auto/realtime 模式控制）
     *   <li>{@link Abort} — {@code abort}（设备打断当前播放）
     *   <li>{@link Goodbye} — {@code goodbye}（关闭音频会话；收到后不应回发 goodbye）
     *   <li>{@link Unknown} — 未识别或损坏的消息
     * </ul>
     */
    public sealed interface DeviceEvent {

        /**
         * {@code hello}：设备握手。
         *
         * @param version 协议版本
         * @param sampleRate 设备上行采样率
         * @param frameDurationMs 设备上行 Opus 帧长（毫秒）
         */
        record Hello(int version, int sampleRate, int frameDurationMs) implements DeviceEvent {}

        /**
         * {@code listen}：聆听模式控制。
         *
         * @param state {@code start} / {@code detect} / {@code stop}
         * @param mode {@code manual} / {@code auto} / {@code realtime}
         * @param text 文本（state=detect 时设备直发的文本，可能为 {@code null}）
         */
        record Listen(String state, String mode, String text) implements DeviceEvent {}

        /**
         * {@code abort}：设备要求立即打断当前回答。
         *
         * @param reason 打断原因
         */
        record Abort(String reason) implements DeviceEvent {}

        /**
         * {@code goodbye}：设备主动结束当前语音会话（服务端收到后关闭会话且不回发 goodbye）。
         *
         * @param sessionId 会话 ID（可空串）
         */
        record Goodbye(String sessionId) implements DeviceEvent {}

        /**
         * 未识别或损坏的设备消息。
         *
         * @param type 原始 type 字段，或占位串 {@code <invalid-json>}
         */
        record Unknown(String type) implements DeviceEvent {}
    }

    /**
     * 解析设备上行 JSON 消息。
     *
     * @param json 设备文本帧
     * @return 解析出的事件；JSON 损坏或 type 未识别时返回 {@link DeviceEvent.Unknown}
     */
    public static DeviceEvent parseDeviceEvent(String json) {
        Map<String, Object> root = Json.tryParseObject(json);
        if (root == null) return new DeviceEvent.Unknown("<invalid-json>");
        return parseDeviceEvent(root);
    }

    /** 从已解析的 JSON 根对象构造设备事件（供已解析过 JSON 的传输适配器复用，避免重复解析）。 */
    static DeviceEvent parseDeviceEvent(Map<String, Object> root) {
        String type = Json.str(root.get("type"), "");
        return switch (type) {
            case "hello" ->
                    new DeviceEvent.Hello(
                            Json.intAt(root, 1, "version"),
                            Json.intAt(root, 16000, "audio_params", "sample_rate"),
                            Json.intAt(root, 60, "audio_params", "frame_duration"));
            case "listen" ->
                    new DeviceEvent.Listen(
                            Json.str(root.get("state"), ""),
                            Json.str(root.get("mode"), "auto"),
                            Json.str(root.get("text"), null));
            case "abort" -> new DeviceEvent.Abort(Json.str(root.get("reason"), ""));
            case "goodbye" -> new DeviceEvent.Goodbye(Json.str(root.get("session_id"), ""));
            default -> new DeviceEvent.Unknown(type);
        };
    }

    /**
     * 生成服务端 {@code hello}（下行采样率 24kHz、帧长 60ms 的默认协商）。
     *
     * @param sessionId 会话 ID
     * @return JSON 文本帧
     */
    public static String serverHello(String sessionId) {
        return serverHello(sessionId, 24000, 60);
    }

    /**
     * 生成服务端 {@code hello}，声明下行 Opus 音频参数。
     *
     * @param sessionId 会话 ID
     * @param sampleRate 下行采样率
     * @param frameDurationMs 下行帧长（毫秒）
     * @return JSON 文本帧
     */
    public static String serverHello(String sessionId, int sampleRate, int frameDurationMs) {
        return serverHello(sessionId, sampleRate, frameDurationMs, 1);
    }

    /**
     * 生成带协商版本字段的服务端 {@code hello}（version 不为 1 时附带 {@code "version"} 字段）。
     *
     * @param sessionId 会话 ID
     * @param sampleRate 下行采样率
     * @param frameDurationMs 下行帧长（毫秒）
     * @param version 协商的二进制协议版本（1/2/3）
     * @return JSON 文本帧
     */
    public static String serverHello(
            String sessionId, int sampleRate, int frameDurationMs, int version) {
        Map<String, Object> message = base("hello", sessionId);
        if (version != 1) message.put("version", version);
        message.put("transport", "websocket");
        Map<String, Object> audio = new LinkedHashMap<>();
        audio.put("format", "opus");
        audio.put("sample_rate", sampleRate);
        audio.put("channels", 1);
        audio.put("frame_duration", frameDurationMs);
        message.put("audio_params", audio);
        return Json.stringify(message);
    }

    /**
     * 生成 {@code stt} 消息（上报识别文本）。
     *
     * @param sessionId 会话 ID
     * @param text 识别文本
     * @return JSON 文本帧
     */
    public static String stt(String sessionId, String text) {
        Map<String, Object> m = base("stt", sessionId);
        m.put("text", text);
        return Json.stringify(m);
    }

    /**
     * 生成 {@code tts} 状态消息（{@code start} / {@code stop}）。
     *
     * @param sessionId 会话 ID
     * @param state TTS 状态
     * @return JSON 文本帧
     */
    public static String tts(String sessionId, String state) {
        Map<String, Object> m = base("tts", sessionId);
        m.put("state", state);
        return Json.stringify(m);
    }

    /**
     * 生成 {@code tts} {@code sentence_start} 消息（当前句文本，供设备字幕显示）。
     *
     * @param sessionId 会话 ID
     * @param text 当前句文本
     * @return JSON 文本帧
     */
    public static String ttsSentenceStart(String sessionId, String text) {
        Map<String, Object> m = base("tts", sessionId);
        m.put("state", "sentence_start");
        m.put("text", text);
        return Json.stringify(m);
    }

    /**
     * 生成 {@code llm} 消息（回答情感与表情，{@code text} 为 emotion 对应 emoji）。
     *
     * @param sessionId 会话 ID
     * @param emotion 情绪词（见 {@code EmotionResolver} 词表）
     * @return JSON 文本帧
     */
    public static String llm(String sessionId, String emotion) {
        Map<String, Object> m = base("llm", sessionId);
        m.put("emotion", emotion);
        m.put("text", emojiOf(emotion));
        return Json.stringify(m);
    }

    private static String emojiOf(String emotion) {
        return switch (emotion) {
            case "happy" -> "😀";
            case "sad" -> "😢";
            case "angry" -> "😠";
            case "scared" -> "😨";
            case "surprised" -> "😮";
            case "sleepy" -> "😪";
            case "loving" -> "😘";
            default -> "🙂";
        };
    }

    private static Map<String, Object> base(String type, String sessionId) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", type);
        message.put("session_id", sessionId);
        return message;
    }
}
