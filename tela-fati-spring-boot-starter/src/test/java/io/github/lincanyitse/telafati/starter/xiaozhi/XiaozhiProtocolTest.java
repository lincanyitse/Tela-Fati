package io.github.lincanyitse.telafati.starter.xiaozhi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

class XiaozhiProtocolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void parsesHelloWithAudioParams() {
        String json = """
                {"type":"hello","version":1,"features":{"mcp":true},"transport":"websocket",
                 "audio_params":{"format":"opus","sample_rate":16000,"channels":1,"frame_duration":60}}""";
        XiaozhiProtocol.DeviceEvent.Hello hello = assertInstanceOf(
                XiaozhiProtocol.DeviceEvent.Hello.class,
                XiaozhiProtocol.parseDeviceEvent(json));
        assertEquals(1, hello.version());
        assertEquals(16000, hello.sampleRate());
        assertEquals(60, hello.frameDurationMs());
    }

    @Test
    void parsesListenStatesAndModes() {
        XiaozhiProtocol.DeviceEvent.Listen start = assertInstanceOf(
                XiaozhiProtocol.DeviceEvent.Listen.class,
                XiaozhiProtocol.parseDeviceEvent(
                        "{\"session_id\":\"s\",\"type\":\"listen\",\"state\":\"start\",\"mode\":\"manual\"}"));
        assertEquals("start", start.state());
        assertEquals("manual", start.mode());

        XiaozhiProtocol.DeviceEvent.Listen detect = assertInstanceOf(
                XiaozhiProtocol.DeviceEvent.Listen.class,
                XiaozhiProtocol.parseDeviceEvent(
                        "{\"type\":\"listen\",\"state\":\"detect\",\"text\":\"你好小智\"}"));
        assertEquals("detect", detect.state());
        assertEquals("你好小智", detect.text());
        assertEquals("auto", detect.mode());   // mode 缺省 auto
    }

    @Test
    void parsesAbortAndToleratesUnknown() {
        XiaozhiProtocol.DeviceEvent.Abort abort = assertInstanceOf(
                XiaozhiProtocol.DeviceEvent.Abort.class,
                XiaozhiProtocol.parseDeviceEvent(
                        "{\"type\":\"abort\",\"reason\":\"wake_word_detected\"}"));
        assertEquals("wake_word_detected", abort.reason());

        XiaozhiProtocol.DeviceEvent.Unknown mcp = assertInstanceOf(
                XiaozhiProtocol.DeviceEvent.Unknown.class,
                XiaozhiProtocol.parseDeviceEvent("{\"type\":\"mcp\",\"payload\":{}}"));
        assertEquals("mcp", mcp.type());
        assertInstanceOf(XiaozhiProtocol.DeviceEvent.Unknown.class,
                XiaozhiProtocol.parseDeviceEvent("not-json"));
    }

    @Test
    void encodesServerMessages() throws Exception {
        JsonNode hello = MAPPER.readTree(XiaozhiProtocol.serverHello("sess_1"));
        assertEquals("hello", hello.path("type").asText());
        assertEquals("sess_1", hello.path("session_id").asText());
        assertEquals("websocket", hello.path("transport").asText());
        assertEquals(24000, hello.path("audio_params").path("sample_rate").asInt());
        assertEquals(60, hello.path("audio_params").path("frame_duration").asInt());

        JsonNode stt = MAPPER.readTree(XiaozhiProtocol.stt("sess_1", "你好"));
        assertEquals("stt", stt.path("type").asText());
        assertEquals("你好", stt.path("text").asText());

        JsonNode tts = MAPPER.readTree(XiaozhiProtocol.tts("sess_1", "start"));
        assertEquals("tts", tts.path("type").asText());
        assertEquals("start", tts.path("state").asText());

        JsonNode llm = MAPPER.readTree(XiaozhiProtocol.llm("sess_1", "happy"));
        assertEquals("happy", llm.path("emotion").asText());
        assertEquals("😀", llm.path("text").asText());
    }

    @Test
    void emotionResolverUsesKeywordHeuristic() {
        io.github.lincanyitse.telafati.starter.EmotionResolver resolver =
                io.github.lincanyitse.telafati.starter.EmotionResolver.keywordHeuristic();
        assertEquals("happy", resolver.resolve("哈哈你太棒了"));
        assertEquals("sad", resolver.resolve("我有点难过"));
        assertEquals("angry", resolver.resolve("气死我了"));
        assertEquals("loving", resolver.resolve("谢谢你"));
        assertEquals("neutral", resolver.resolve("今天天气怎么样"));
        assertEquals("neutral", resolver.resolve(null));
        assertEquals("sleepy", resolver.resolve("好困啊"));
        assertNull(XiaozhiProtocol.parseDeviceEvent("{\"type\":\"listen\"}")
                instanceof XiaozhiProtocol.DeviceEvent.Listen l ? l.text() : "x");
    }
}
