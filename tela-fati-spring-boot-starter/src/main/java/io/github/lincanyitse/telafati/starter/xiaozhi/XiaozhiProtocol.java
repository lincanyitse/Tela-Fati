package io.github.lincanyitse.telafati.starter.xiaozhi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * xiaozhi-esp32 WebSocket 协议编解码（依据官方 docs/websocket_zh.md），纯函数。
 * 解析对未知消息宽容（返回 {@link DeviceEvent.Unknown}）。
 */
public final class XiaozhiProtocol {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private XiaozhiProtocol() {
    }

    /** 设备 → 服务器消息。 */
    public sealed interface DeviceEvent {

        /** hello：设备握手，携带上行音频参数 */
        record Hello(int version, int sampleRate, int frameDurationMs) implements DeviceEvent {
        }

        /** listen：state = start / stop / detect；mode = auto / manual / realtime */
        record Listen(String state, String mode, String text) implements DeviceEvent {
        }

        /** abort：设备本地唤醒词触发的打断 */
        record Abort(String reason) implements DeviceEvent {
        }

        /** mcp 或其他未识别消息（宽容忽略） */
        record Unknown(String type) implements DeviceEvent {
        }
    }

    public static DeviceEvent parseDeviceEvent(String json) {
        final JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (IOException e) {
            return new DeviceEvent.Unknown("<invalid-json>");
        }
        String type = root.path("type").asText("");
        return switch (type) {
            case "hello" -> {
                JsonNode audio = root.path("audio_params");
                yield new DeviceEvent.Hello(
                        root.path("version").asInt(1),
                        audio.path("sample_rate").asInt(16000),
                        audio.path("frame_duration").asInt(60));
            }
            case "listen" -> new DeviceEvent.Listen(
                    root.path("state").asText(""),
                    root.path("mode").asText("auto"),
                    root.path("text").asText(null));
            case "abort" -> new DeviceEvent.Abort(root.path("reason").asText(""));
            default -> new DeviceEvent.Unknown(type);
        };
    }

    /** 服务器握手应答：下行 opus / 24kHz / 60ms。 */
    public static String serverHello(String sessionId) {
        Map<String, Object> message = base("hello", sessionId);
        message.put("transport", "websocket");
        message.put("audio_params", Map.of(
                "format", "opus",
                "sample_rate", 24000,
                "channels", 1,
                "frame_duration", 60));
        return encode(message);
    }

    /** 语音识别结果（设备屏幕显示）。 */
    public static String stt(String sessionId, String text) {
        Map<String, Object> message = base("stt", sessionId);
        message.put("text", text);
        return encode(message);
    }

    /** TTS 播放许可门：start 后设备收帧播放，stop 结束。 */
    public static String tts(String sessionId, String state) {
        Map<String, Object> message = base("tts", sessionId);
        message.put("state", state);
        return encode(message);
    }

    /** 情感下发：设备切换表情。 */
    public static String llm(String sessionId, Emotion emotion) {
        Map<String, Object> message = base("llm", sessionId);
        message.put("emotion", emotion.name());
        message.put("text", emotion.emoji());
        return encode(message);
    }

    /** 情感（设备表情），name 取 xiaozhi 固件支持的表情名。 */
    public record Emotion(String name, String emoji) {
    }

    /**
     * v1 启发式情感推断：基于用户话语的关键词共情镜像（无 LLM 调用）。
     * 精确的回答文本情感需管线暴露文本流，见 README 限制。
     */
    public static Emotion guessEmotion(String userText) {
        if (userText == null) {
            return new Emotion("neutral", "🙂");
        }
        if (containsAny(userText, "哈哈", "开心", "太好了", "棒", "高兴", "笑话")) {
            return new Emotion("happy", "😀");
        }
        if (containsAny(userText, "难过", "伤心", "哭", "委屈", "失落")) {
            return new Emotion("sad", "😢");
        }
        if (containsAny(userText, "生气", "气死", "烦死", "讨厌")) {
            return new Emotion("angry", "😠");
        }
        if (containsAny(userText, "害怕", "吓人", "恐怖", "怕")) {
            return new Emotion("scared", "😨");
        }
        if (containsAny(userText, "惊讶", "哇", "竟然", "居然")) {
            return new Emotion("surprised", "😮");
        }
        if (containsAny(userText, "累", "困", "想睡")) {
            return new Emotion("sleepy", "😪");
        }
        if (containsAny(userText, "谢谢", "感谢", "爱你")) {
            return new Emotion("loving", "😘");
        }
        return new Emotion("neutral", "🙂");
    }

    private static boolean containsAny(String text, String... keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> base(String type, String sessionId) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", type);
        message.put("session_id", sessionId);
        return message;
    }

    private static String encode(Map<String, Object> message) {
        try {
            return MAPPER.writeValueAsString(message);
        } catch (IOException e) {
            throw new UncheckedIOException("编码 xiaozhi 消息失败: " + message.get("type"), e);
        }
    }
}
