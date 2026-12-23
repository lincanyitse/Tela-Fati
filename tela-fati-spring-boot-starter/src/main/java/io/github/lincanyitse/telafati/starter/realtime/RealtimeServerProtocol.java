package io.github.lincanyitse.telafati.starter.realtime;

import io.github.lincanyitse.telafati.json.Json;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * OpenAI Realtime API（GA 形状）服务端协议编解码（纯函数，基于自研 Json 零 Jackson 依赖）。 未知或损坏事件宽容返回 {@link
 * ClientEvent.Unknown}，不抛异常断连。
 */
public final class RealtimeServerProtocol {

    private RealtimeServerProtocol() {}

    /**
     * 客户端事件（上行 JSON 解析结果）。
     *
     * <ul>
     *   <li>{@link SessionUpdate} — {@code session.update}
     *   <li>{@link AudioAppend} — {@code input_audio_buffer.append}
     *   <li>{@link ResponseCancel} — {@code response.cancel}
     *   <li>{@link Unknown} — 未识别或损坏的事件（宽容处理，不断连）
     * </ul>
     */
    public sealed interface ClientEvent {

        /** {@code session.update}：更新会话指令（system 提示词）与输出语音。 */
        record SessionUpdate(String instructions, String voice) implements ClientEvent {}

        /** {@code input_audio_buffer.append}：追加 24kHz PCM16 上行音频（Base64 解码后）。 */
        record AudioAppend(byte[] pcm24k) implements ClientEvent {}

        /** {@code response.cancel}：客户端打断当前回答。 */
        record ResponseCancel() implements ClientEvent {}

        /**
         * 未识别或损坏的客户端事件。
         *
         * @param type 原始 type 字段，或占位串 {@code <invalid-json>} / {@code <invalid-base64>}
         */
        record Unknown(String type) implements ClientEvent {}
    }

    /**
     * 解析客户端上行 JSON 事件。
     *
     * @param json 客户端文本帧
     * @return 解析出的事件；JSON 损坏、Base64 非法或 type 未识别时返回 {@link ClientEvent.Unknown}
     */
    public static ClientEvent parseClientEvent(String json) {
        Map<String, Object> root = Json.tryParseObject(json);
        if (root == null) return new ClientEvent.Unknown("<invalid-json>");
        String type = Json.str(root.get("type"), "");
        return switch (type) {
            case "session.update" -> {
                Map<String, Object> session = Json.asObject(root.get("session"));
                String instructions =
                        session != null ? Json.str(session.get("instructions"), null) : null;
                String voice =
                        session != null
                                ? Json.str(Json.at(session, "audio", "output", "voice"), null)
                                : null;
                if (voice == null && session != null) voice = Json.str(session.get("voice"), null);
                yield new ClientEvent.SessionUpdate(instructions, voice);
            }
            case "input_audio_buffer.append" -> {
                String audio = Json.str(root.get("audio"), "");
                try {
                    yield new ClientEvent.AudioAppend(Base64.getDecoder().decode(audio));
                } catch (IllegalArgumentException e) {
                    yield new ClientEvent.Unknown("<invalid-base64>");
                }
            }
            case "response.cancel" -> new ClientEvent.ResponseCancel();
            default -> new ClientEvent.Unknown(type);
        };
    }

    /**
     * 生成 {@code session.created} 事件（连接建立后首帧下发）。
     *
     * @param sessionId 会话 ID
     * @param model 模型名（写入 session.model）
     * @return JSON 文本帧
     */
    public static String sessionCreated(String sessionId, String model) {
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("id", sessionId);
        session.put("object", "realtime.session");
        session.put("model", model);
        return encode("session.created", Map.of("session", session));
    }

    /**
     * 生成 {@code session.updated} 事件（应答 {@code session.update}）。
     *
     * @param sessionId 会话 ID
     * @return JSON 文本帧
     */
    public static String sessionUpdated(String sessionId) {
        return encode("session.updated", Map.of("session", Map.of("id", sessionId)));
    }

    /** 生成 {@code input_audio_buffer.speech_started} 事件（VAD 检测到语音开始）。 */
    public static String speechStarted() {
        return encode("input_audio_buffer.speech_started", Map.of());
    }

    /** 生成 {@code input_audio_buffer.speech_stopped} 事件（VAD 检测到语音结束）。 */
    public static String speechStopped() {
        return encode("input_audio_buffer.speech_stopped", Map.of());
    }

    /**
     * 生成 {@code conversation.item.input_audio_transcription.completed} 事件（识别结果）。
     *
     * @param transcript 识别文本
     * @return JSON 文本帧
     */
    public static String transcriptionCompleted(String transcript) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("item_id", newId("item"));
        m.put("transcript", transcript);
        return encode("conversation.item.input_audio_transcription.completed", m);
    }

    /**
     * 生成 {@code response.created} 事件（回答开始）。
     *
     * @param responseId 回答 ID
     * @return JSON 文本帧
     */
    public static String responseCreated(String responseId) {
        return encode("response.created", Map.of("response", Map.of("id", responseId)));
    }

    /**
     * 生成 {@code response.output_audio.delta} 事件（回答音频增量，24kHz PCM16 Base64）。
     *
     * @param responseId 回答 ID
     * @param pcm24k 24kHz PCM16 音频块
     * @return JSON 文本帧
     */
    public static String audioDelta(String responseId, byte[] pcm24k) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("response_id", responseId);
        m.put("delta", Base64.getEncoder().encodeToString(pcm24k));
        return encode("response.output_audio.delta", m);
    }

    /**
     * 生成 {@code response.done} 事件（回答结束，含打断取消）。
     *
     * @param responseId 回答 ID
     * @param status 状态，如 {@code completed} / {@code cancelled}
     * @return JSON 文本帧
     */
    public static String responseDone(String responseId, String status) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", responseId);
        resp.put("status", status);
        return encode("response.done", Map.of("response", resp));
    }

    /**
     * 生成 {@code error} 事件。
     *
     * @param code 错误码（如 {@code invalid_api_key} / {@code server_busy} / {@code pipeline_error}）
     * @param message 错误描述
     * @return JSON 文本帧
     */
    public static String error(String code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("type", "server_error");
        err.put("code", code);
        err.put("message", message);
        return encode("error", Map.of("error", err));
    }

    /**
     * 生成带前缀的随机 ID（如 {@code sess_xxx} / {@code resp_xxx} / {@code evt_xxx}）。
     *
     * @param prefix ID 前缀
     * @return {@code 前缀_uuid去横线}
     */
    public static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String encode(String type, Map<String, Object> fields) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_id", newId("evt"));
        event.put("type", type);
        event.putAll(fields);
        return Json.stringify(event);
    }
}
