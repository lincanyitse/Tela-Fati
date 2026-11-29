package io.github.lincanyitse.telafati.starter.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RealtimeServerProtocolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void parsesSessionUpdateWithGaVoiceShape() {
        String json = """
                {"type":"session.update","session":{"instructions":"你是助手",
                 "audio":{"output":{"voice":"alloy"}}}}""";
        RealtimeServerProtocol.ClientEvent event = RealtimeServerProtocol.parseClientEvent(json);
        RealtimeServerProtocol.ClientEvent.SessionUpdate update =
                assertInstanceOf(RealtimeServerProtocol.ClientEvent.SessionUpdate.class, event);
        assertEquals("你是助手", update.instructions());
        assertEquals("alloy", update.voice());
    }

    @Test
    void parsesSessionUpdateWithBetaVoiceShape() {
        String json = """
                {"type":"session.update","session":{"voice":"coral"}}""";
        RealtimeServerProtocol.ClientEvent.SessionUpdate update =
                assertInstanceOf(RealtimeServerProtocol.ClientEvent.SessionUpdate.class,
                        RealtimeServerProtocol.parseClientEvent(json));
        assertNull(update.instructions());
        assertEquals("coral", update.voice());
    }

    @Test
    void parsesAudioAppendBase64() {
        byte[] pcm = "pcm-data".getBytes(StandardCharsets.UTF_8);
        String json = "{\"type\":\"input_audio_buffer.append\",\"audio\":\""
                + Base64.getEncoder().encodeToString(pcm) + "\"}";
        RealtimeServerProtocol.ClientEvent.AudioAppend append =
                assertInstanceOf(RealtimeServerProtocol.ClientEvent.AudioAppend.class,
                        RealtimeServerProtocol.parseClientEvent(json));
        assertArrayEquals(pcm, append.pcm24k());
    }

    @Test
    void unknownAndInvalidEventsAreTolerated() {
        assertInstanceOf(RealtimeServerProtocol.ClientEvent.ResponseCancel.class,
                RealtimeServerProtocol.parseClientEvent("{\"type\":\"response.cancel\"}"));
        RealtimeServerProtocol.ClientEvent.Unknown unknown =
                assertInstanceOf(RealtimeServerProtocol.ClientEvent.Unknown.class,
                        RealtimeServerProtocol.parseClientEvent("{\"type\":\"conversation.item.create\"}"));
        assertEquals("conversation.item.create", unknown.type());
        assertInstanceOf(RealtimeServerProtocol.ClientEvent.Unknown.class,
                RealtimeServerProtocol.parseClientEvent("not-json"));
    }

    @Test
    void encodesServerEvents() throws Exception {
        JsonNode created = MAPPER.readTree(RealtimeServerProtocol.sessionCreated("sess_1", "tela-fati"));
        assertEquals("session.created", created.path("type").asText());
        assertEquals("sess_1", created.path("session").path("id").asText());
        assertTrue(created.has("event_id"));

        byte[] pcm = new byte[]{1, 2, 3, 4};
        JsonNode delta = MAPPER.readTree(RealtimeServerProtocol.audioDelta("resp_1", pcm));
        assertEquals("response.output_audio.delta", delta.path("type").asText());
        assertEquals("resp_1", delta.path("response_id").asText());
        assertArrayEquals(pcm, Base64.getDecoder().decode(delta.path("delta").asText()));

        JsonNode done = MAPPER.readTree(RealtimeServerProtocol.responseDone("resp_1", "cancelled"));
        assertEquals("cancelled", done.path("response").path("status").asText());

        JsonNode error = MAPPER.readTree(RealtimeServerProtocol.error("unknown_event", "bad"));
        assertEquals("error", error.path("type").asText());
        assertEquals("unknown_event", error.path("error").path("code").asText());
    }
}
