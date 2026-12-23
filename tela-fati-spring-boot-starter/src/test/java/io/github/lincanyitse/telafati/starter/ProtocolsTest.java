package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.starter.realtime.RealtimeServerProtocol;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiProtocol;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProtocolsTest {

    @Test
    void realtimeParsesGaAndBetaShapesAndToleratesBadInput() {
        RealtimeServerProtocol.ClientEvent ga =
                RealtimeServerProtocol.parseClientEvent(
                        "{\"type\":\"session.update\",\"session\":{\"instructions\":\"你是助手\",\"audio\":{\"output\":{\"voice\":\"alloy\"}}}}");
        RealtimeServerProtocol.ClientEvent.SessionUpdate u =
                assertInstanceOf(RealtimeServerProtocol.ClientEvent.SessionUpdate.class, ga);
        assertEquals("你是助手", u.instructions());
        assertEquals("alloy", u.voice());

        RealtimeServerProtocol.ClientEvent beta =
                RealtimeServerProtocol.parseClientEvent(
                        "{\"type\":\"session.update\",\"session\":{\"voice\":\"coral\"}}");
        RealtimeServerProtocol.ClientEvent.SessionUpdate ub =
                assertInstanceOf(RealtimeServerProtocol.ClientEvent.SessionUpdate.class, beta);
        assertNull(ub.instructions());
        assertEquals("coral", ub.voice());

        byte[] pcm = "pcm-data".getBytes(StandardCharsets.UTF_8);
        RealtimeServerProtocol.ClientEvent.AudioAppend append =
                assertInstanceOf(
                        RealtimeServerProtocol.ClientEvent.AudioAppend.class,
                        RealtimeServerProtocol.parseClientEvent(
                                "{\"type\":\"input_audio_buffer.append\",\"audio\":\""
                                        + Base64.getEncoder().encodeToString(pcm)
                                        + "\"}"));
        assertArrayEquals(pcm, append.pcm24k());

        assertInstanceOf(
                RealtimeServerProtocol.ClientEvent.ResponseCancel.class,
                RealtimeServerProtocol.parseClientEvent("{\"type\":\"response.cancel\"}"));
        assertInstanceOf(
                RealtimeServerProtocol.ClientEvent.Unknown.class,
                RealtimeServerProtocol.parseClientEvent(
                        "{\"type\":\"input_audio_buffer.append\",\"audio\":\"@@@not-base64@@@\"}"));
        assertInstanceOf(
                RealtimeServerProtocol.ClientEvent.Unknown.class,
                RealtimeServerProtocol.parseClientEvent("not-json"));

        Map<String, Object> created =
                Json.parseObject(RealtimeServerProtocol.sessionCreated("sess_1", "tela-fati"));
        assertEquals("session.created", created.get("type"));
        assertNotNull(created.get("event_id"));
        assertEquals("sess_1", Json.at(created, "session", "id"));

        byte[] outPcm = new byte[] {1, 2, 3, 4};
        Map<String, Object> delta =
                Json.parseObject(RealtimeServerProtocol.audioDelta("resp_1", outPcm));
        assertEquals("response.output_audio.delta", delta.get("type"));
        assertArrayEquals(outPcm, Base64.getDecoder().decode((String) delta.get("delta")));

        Map<String, Object> done =
                Json.parseObject(RealtimeServerProtocol.responseDone("resp_1", "cancelled"));
        assertEquals("cancelled", Json.at(done, "response", "status"));
    }

    @Test
    void xiaozhiParsesAndEncodesProtocolMessages() {
        XiaozhiProtocol.DeviceEvent.Hello hello =
                assertInstanceOf(
                        XiaozhiProtocol.DeviceEvent.Hello.class,
                        XiaozhiProtocol.parseDeviceEvent(
                                "{\"type\":\"hello\",\"version\":1,\"transport\":\"websocket\",\"audio_params\":{\"format\":\"opus\",\"sample_rate\":16000,\"channels\":1,\"frame_duration\":60}}"));
        assertEquals(1, hello.version());
        assertEquals(16000, hello.sampleRate());
        assertEquals(60, hello.frameDurationMs());

        XiaozhiProtocol.DeviceEvent.Listen listen =
                assertInstanceOf(
                        XiaozhiProtocol.DeviceEvent.Listen.class,
                        XiaozhiProtocol.parseDeviceEvent(
                                "{\"type\":\"listen\",\"state\":\"start\",\"mode\":\"manual\"}"));
        assertEquals("start", listen.state());
        assertEquals("manual", listen.mode());
        assertNull(listen.text());

        XiaozhiProtocol.DeviceEvent.Listen detect =
                assertInstanceOf(
                        XiaozhiProtocol.DeviceEvent.Listen.class,
                        XiaozhiProtocol.parseDeviceEvent(
                                "{\"type\":\"listen\",\"state\":\"detect\",\"text\":\"你好小智\"}"));
        assertEquals("auto", detect.mode());
        assertEquals("你好小智", detect.text());

        assertEquals(
                "wake_word_detected",
                ((XiaozhiProtocol.DeviceEvent.Abort)
                                XiaozhiProtocol.parseDeviceEvent(
                                        "{\"type\":\"abort\",\"reason\":\"wake_word_detected\"}"))
                        .reason());
        assertInstanceOf(
                XiaozhiProtocol.DeviceEvent.Unknown.class,
                XiaozhiProtocol.parseDeviceEvent("not-json"));
        assertInstanceOf(
                XiaozhiProtocol.DeviceEvent.Unknown.class,
                XiaozhiProtocol.parseDeviceEvent("{\"type\":\"mcp\"}"));

        Map<String, Object> sh = Json.parseObject(XiaozhiProtocol.serverHello("s1"));
        assertEquals("hello", sh.get("type"));
        assertEquals(24000, Json.intAt(sh, 0, "audio_params", "sample_rate"));
        assertEquals(60, Json.intAt(sh, 0, "audio_params", "frame_duration"));

        Map<String, Object> ss = Json.parseObject(XiaozhiProtocol.ttsSentenceStart("s1", "你好"));
        assertEquals("sentence_start", ss.get("state"));
        assertEquals("你好", ss.get("text"));

        Map<String, Object> llm = Json.parseObject(XiaozhiProtocol.llm("s1", "happy"));
        assertEquals("happy", llm.get("emotion"));
        assertEquals("😀", llm.get("text"));
    }
}
