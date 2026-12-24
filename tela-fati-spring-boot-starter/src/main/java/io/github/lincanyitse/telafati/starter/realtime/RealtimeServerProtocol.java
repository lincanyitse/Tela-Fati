package io.github.lincanyitse.telafati.starter.realtime;

import io.github.lincanyitse.telafati.json.Json;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * OpenAI Realtime API（GA 形状，兼容部分 beta 字段）服务端协议编解码（纯函数，基于自研 Json 零 Jackson 依赖）。 未知或损坏事件宽容返回 {@link
 * ClientEvent.Unknown}，不抛异常断连。
 */
public final class RealtimeServerProtocol {

    private RealtimeServerProtocol() {}

    /** 客户端事件（上行 JSON 解析结果）。 */
    public sealed interface ClientEvent {

        /**
         * {@code session.update}：更新会话指令与输出语音，并可选携带 turn_detection（GA {@code
         * audio.input.turn_detection} 或 beta {@code turn_detection}）与 tools/tool_choice。
         *
         * @param instructions system 指令（未提供为 {@code null}）
         * @param voice 语音名（未提供为 {@code null}）
         * @param hasTurnDetection JSON 中是否显式包含 {@code turn_detection} 键（显式 {@code null} 表示关闭服务端
         *     VAD）
         * @param turnDetection 原始 turn_detection 值（Map 或 {@code null}）
         * @param hasTools JSON 中是否显式包含 {@code tools} 键
         * @param tools 会话工具列表（扁平 Realtime 形状或嵌套形状）
         * @param hasToolChoice JSON 中是否显式包含 {@code tool_choice} 键
         * @param toolChoice 原始 tool_choice（String 或 Map）
         */
        record SessionUpdate(
                String instructions,
                String voice,
                boolean hasTurnDetection,
                Object turnDetection,
                boolean hasTools,
                List<Map<String, Object>> tools,
                boolean hasToolChoice,
                Object toolChoice)
                implements ClientEvent {

            /** 兼容旧两参构造（不携带 turn_detection/tools 变更标志）。 */
            public SessionUpdate(String instructions, String voice) {
                this(instructions, voice, false, null, false, null, false, null);
            }

            public SessionUpdate {
                tools = tools == null ? null : List.copyOf(tools);
            }
        }

        /** {@code input_audio_buffer.append}：追加 24kHz PCM16 上行音频（Base64 解码后）。 */
        record AudioAppend(byte[] pcm24k) implements ClientEvent {}

        /** {@code input_audio_buffer.commit}：手动提交输入音频缓冲（只转写提交，不自动触发回复）。 */
        record InputAudioCommit() implements ClientEvent {}

        /** {@code input_audio_buffer.clear}：清空未提交输入音频缓冲。 */
        record InputAudioClear() implements ClientEvent {}

        /**
         * {@code response.create}：主动触发一轮回复（可带 {@code response} 级 instructions/tools/tool_choice
         * 覆盖）。
         *
         * @param responseOverrides {@code response} 字段 Map（未提供为空 Map）
         */
        record ResponseCreate(Map<String, Object> responseOverrides) implements ClientEvent {
            public ResponseCreate {
                responseOverrides =
                        responseOverrides == null
                                ? Map.of()
                                : new LinkedHashMap<>(responseOverrides);
            }
        }

        /**
         * {@code conversation.item.create}：向会话上下文插入一项（消息、function_call_output 等）。
         *
         * @param item 原始 item Map
         * @param previousItemId 前序 item ID（可空）
         */
        record ConversationItemCreate(Map<String, Object> item, String previousItemId)
                implements ClientEvent {
            public ConversationItemCreate {
                item = item == null ? Map.of() : new LinkedHashMap<>(item);
            }
        }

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
            case "session.update" -> parseSessionUpdate(root);
            case "input_audio_buffer.append" -> {
                String audio = Json.str(root.get("audio"), "");
                try {
                    yield new ClientEvent.AudioAppend(Base64.getDecoder().decode(audio));
                } catch (IllegalArgumentException e) {
                    yield new ClientEvent.Unknown("<invalid-base64>");
                }
            }
            case "input_audio_buffer.commit" -> new ClientEvent.InputAudioCommit();
            case "input_audio_buffer.clear" -> new ClientEvent.InputAudioClear();
            case "response.create" -> {
                Map<String, Object> r = Json.asObject(root.get("response"));
                yield new ClientEvent.ResponseCreate(r == null ? Map.of() : r);
            }
            case "conversation.item.create" -> {
                Map<String, Object> item = Json.asObject(root.get("item"));
                String prev = Json.str(root.get("previous_item_id"), null);
                yield item == null || item.isEmpty()
                        ? new ClientEvent.Unknown("conversation.item.create")
                        : new ClientEvent.ConversationItemCreate(item, prev);
            }
            case "response.cancel" -> new ClientEvent.ResponseCancel();
            default -> new ClientEvent.Unknown(type);
        };
    }

    private static ClientEvent parseSessionUpdate(Map<String, Object> root) {
        Map<String, Object> session = Json.asObject(root.get("session"));
        if (session == null) return new ClientEvent.SessionUpdate(null, null);
        String instructions = Json.str(session.get("instructions"), null);
        String voice = Json.str(Json.at(session, "audio", "output", "voice"), null);
        if (voice == null) voice = Json.str(session.get("voice"), null);

        boolean hasTurnDetection = false;
        Object turnDetection = null;
        Map<String, Object> inputAudio = Json.asObject(Json.at(session, "audio", "input"));
        if (inputAudio != null && inputAudio.containsKey("turn_detection")) {
            hasTurnDetection = true;
            turnDetection = inputAudio.get("turn_detection");
        } else if (session.containsKey("turn_detection")) {
            hasTurnDetection = true;
            turnDetection = session.get("turn_detection");
        }

        boolean hasTools = session.containsKey("tools");
        List<Map<String, Object>> tools = null;
        if (hasTools) {
            List<Object> rawTools = Json.asList(session.get("tools"));
            tools = new ArrayList<>();
            if (rawTools != null) {
                for (Object o : rawTools) {
                    Map<String, Object> m = Json.asObject(o);
                    if (m != null) tools.add(new LinkedHashMap<>(m));
                }
            }
        }
        boolean hasToolChoice = session.containsKey("tool_choice");
        Object toolChoice = hasToolChoice ? session.get("tool_choice") : null;

        return new ClientEvent.SessionUpdate(
                instructions,
                voice,
                hasTurnDetection,
                turnDetection,
                hasTools,
                tools,
                hasToolChoice,
                toolChoice);
    }

    /** 生成 {@code session.created} 事件。 */
    public static String sessionCreated(String sessionId, String model) {
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("id", sessionId);
        session.put("object", "realtime.session");
        session.put("model", model);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("session", session);
        return encode("session.created", fields);
    }

    /** 生成基础 {@code session.updated} 事件（与旧行为完全一致）。 */
    public static String sessionUpdated(String sessionId) {
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("id", sessionId);
        return encode("session.updated", singleton("session", session));
    }

    /** 生成携带生效会话字段快照的 {@code session.updated} 事件。 */
    public static String sessionUpdated(String sessionId, Map<String, Object> sessionFields) {
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("id", sessionId);
        if (sessionFields != null) session.putAll(sessionFields);
        return encode("session.updated", singleton("session", session));
    }

    /** 生成 {@code input_audio_buffer.speech_started} 事件。 */
    public static String speechStarted() {
        return encode("input_audio_buffer.speech_started", Map.of());
    }

    /** 生成 {@code input_audio_buffer.speech_stopped} 事件。 */
    public static String speechStopped() {
        return encode("input_audio_buffer.speech_stopped", Map.of());
    }

    /** 生成基础 {@code input_audio_buffer.committed} 事件（保持独立 helper 便于直接测试）。 */
    public static String inputAudioBufferCommitted(String itemId, String previousItemId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("item_id", itemId);
        if (previousItemId != null) m.put("previous_item_id", previousItemId);
        return encode("input_audio_buffer.committed", m);
    }

    /** 生成 {@code input_audio_buffer.cleared} 事件。 */
    public static String inputAudioBufferCleared() {
        return encode("input_audio_buffer.cleared", Map.of());
    }

    /**
     * 生成 {@code conversation.item.input_audio_transcription.completed} 事件（旧签名，随机 item_id）。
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

    /** 生成带指定 {@code item_id} 的转写完成事件（手动 commit 时与 committed 事件对应同一 item）。 */
    public static String transcriptionCompleted(String itemId, String transcript) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("item_id", itemId);
        m.put("transcript", transcript);
        return encode("conversation.item.input_audio_transcription.completed", m);
    }

    /** 生成 {@code conversation.item.added} 事件。 */
    public static String conversationItemAdded(Map<String, Object> item, String previousItemId) {
        return encode("conversation.item.added", itemFields(item, previousItemId));
    }

    /** 生成 {@code conversation.item.done} 事件。 */
    public static String conversationItemDone(Map<String, Object> item, String previousItemId) {
        return encode("conversation.item.done", itemFields(item, previousItemId));
    }

    /** 生成 {@code response.created} 事件（回答开始）。 */
    public static String responseCreated(String responseId) {
        return encode("response.created", singleton("response", singleton("id", responseId)));
    }

    /** 生成 {@code response.output_audio.delta} 事件（24kHz PCM16 Base64）。 */
    public static String audioDelta(String responseId, byte[] pcm24k) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("response_id", responseId);
        m.put("delta", Base64.getEncoder().encodeToString(pcm24k));
        return encode("response.output_audio.delta", m);
    }

    /** 生成 {@code response.function_call_arguments.delta} 事件。 */
    public static String responseFunctionCallArgumentsDelta(
            String responseId, String itemId, int outputIndex, String callId, String delta) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("response_id", responseId);
        m.put("item_id", itemId);
        m.put("output_index", outputIndex);
        m.put("call_id", callId);
        m.put("delta", delta);
        return encode("response.function_call_arguments.delta", m);
    }

    /** 生成 {@code response.function_call_arguments.done} 事件。 */
    public static String responseFunctionCallArgumentsDone(
            String responseId,
            String itemId,
            int outputIndex,
            String callId,
            String name,
            String arguments) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("response_id", responseId);
        m.put("item_id", itemId);
        m.put("output_index", outputIndex);
        m.put("call_id", callId);
        m.put("name", name);
        m.put("arguments", arguments);
        return encode("response.function_call_arguments.done", m);
    }

    /** 生成 {@code response.output_item.added} 事件。 */
    public static String responseOutputItemAdded(
            String responseId, int outputIndex, Map<String, Object> item) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("response_id", responseId);
        m.put("output_index", outputIndex);
        m.put("item", item);
        return encode("response.output_item.added", m);
    }

    /** 生成 {@code response.output_item.done} 事件。 */
    public static String responseOutputItemDone(
            String responseId, int outputIndex, Map<String, Object> item) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("response_id", responseId);
        m.put("output_index", outputIndex);
        m.put("item", item);
        return encode("response.output_item.done", m);
    }

    /**
     * 生成 {@code response.done} 事件（旧签名，形状与历史版本一致）。
     *
     * @param responseId 回答 ID
     * @param status 状态（completed/cancelled/failed 等）
     * @return JSON 文本帧
     */
    public static String responseDone(String responseId, String status) {
        return responseDone(responseId, status, null);
    }

    /** 生成可携带 {@code response.output} 列表的 {@code response.done} 事件（工具调用轮返回 function_call 项）。 */
    public static String responseDone(
            String responseId, String status, List<Map<String, Object>> outputItems) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", responseId);
        resp.put("status", status);
        if (outputItems != null) {
            resp.put("object", "realtime.response");
            resp.put("output", outputItems);
        }
        return encode("response.done", singleton("response", resp));
    }

    /** 生成 {@code error} 事件（旧签名，error.type 固定为 server_error）。 */
    public static String error(String code, String message) {
        return error("server_error", code, message);
    }

    /** 生成可指定 {@code error.type}（如 {@code invalid_request_error}）的 {@code error} 事件。 */
    public static String error(String errorType, String code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("type", errorType);
        err.put("code", code);
        err.put("message", message);
        return encode("error", singleton("error", err));
    }

    /** 生成带前缀的随机 ID（如 {@code sess_xxx} / {@code resp_xxx} / {@code evt_xxx}）。 */
    public static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static Map<String, Object> itemFields(Map<String, Object> item, String previousItemId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("item", item);
        if (previousItemId != null) m.put("previous_item_id", previousItemId);
        return m;
    }

    private static Map<String, Object> singleton(String key, Object value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(key, value);
        return m;
    }

    private static String encode(String type, Map<String, Object> fields) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_id", newId("evt"));
        event.put("type", type);
        event.putAll(fields);
        return Json.stringify(event);
    }
}
