package io.github.lincanyitse.telafati.starter.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * OpenAI Realtime API(GA 形状)服务端协议编解码,纯函数。
 * 解析对未知事件宽容(返回 {@link ClientEvent.Unknown});编码带 event_id。
 */
public final class RealtimeServerProtocol {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RealtimeServerProtocol() {
    }

    /** 客户端 → 服务端事件。 */
    public sealed interface ClientEvent {

        /** session.update:instructions 注入系统提示;voice 仅记录(PCM TTS 不区分音色) */
        record SessionUpdate(String instructions, String voice) implements ClientEvent {
        }

        /** input_audio_buffer.append:PCM16 24kHz mono */
        record AudioAppend(byte[] pcm24k) implements ClientEvent {
        }

        /** response.cancel */
        record ResponseCancel() implements ClientEvent {
        }

        /** 未识别事件(宽容,不断连) */
        record Unknown(String type) implements ClientEvent {
        }
    }

    public static ClientEvent parseClientEvent(String json) {
        final JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (IOException e) {
            return new ClientEvent.Unknown("<invalid-json>");
        }
        String type = root.path("type").asText("");
        return switch (type) {
            case "session.update" -> {
                JsonNode session = root.path("session");
                String instructions = session.path("instructions").asText(null);
                // GA: session.audio.output.voice;beta: session.voice
                String voice = session.path("audio").path("output").path("voice").asText(null);
                if (voice == null) {
                    voice = session.path("voice").asText(null);
                }
                yield new ClientEvent.SessionUpdate(instructions, voice);
            }
            case "input_audio_buffer.append" -> {
                String audio = root.path("audio").asText("");
                yield new ClientEvent.AudioAppend(Base64.getDecoder().decode(audio));
            }
            case "response.cancel" -> new ClientEvent.ResponseCancel();
            default -> new ClientEvent.Unknown(type);
        };
    }

    public static String sessionCreated(String sessionId, String model) {
        return encode("session.created", Map.of("session",
                Map.of("id", sessionId, "object", "realtime.session", "model", model)));
    }

    public static String sessionUpdated(String sessionId) {
        return encode("session.updated", Map.of("session", Map.of("id", sessionId)));
    }

    public static String speechStarted() {
        return encode("input_audio_buffer.speech_started", Map.of());
    }

    public static String speechStopped() {
        return encode("input_audio_buffer.speech_stopped", Map.of());
    }

    public static String transcriptionCompleted(String transcript) {
        return encode("conversation.item.input_audio_transcription.completed",
                Map.of("item_id", newId("item"), "transcript", transcript));
    }

    public static String responseCreated(String responseId) {
        return encode("response.created", Map.of("response", Map.of("id", responseId)));
    }

    public static String audioDelta(String responseId, byte[] pcm24k) {
        return encode("response.output_audio.delta", Map.of(
                "response_id", responseId,
                "delta", Base64.getEncoder().encodeToString(pcm24k)));
    }

    public static String responseDone(String responseId, String status) {
        return encode("response.done", Map.of("response",
                Map.of("id", responseId, "status", status)));
    }

    public static String error(String code, String message) {
        return encode("error", Map.of("error", Map.of("type", "server_error",
                "code", code, "message", message)));
    }

    public static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String encode(String type, Map<String, Object> fields) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_id", newId("evt"));
        event.put("type", type);
        event.putAll(fields);
        try {
            return MAPPER.writeValueAsString(event);
        } catch (IOException e) {
            throw new UncheckedIOException("编码 realtime 事件失败: " + type, e);
        }
    }
}
