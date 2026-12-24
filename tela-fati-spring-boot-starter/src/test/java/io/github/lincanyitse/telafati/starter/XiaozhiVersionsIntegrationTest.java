package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.codec.OpusDecoder;
import io.github.lincanyitse.telafati.codec.OpusEncoder;
import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.starter.support.FakeWebSocketSession;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiBinaryCodec;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiWebSocketHandler;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.AdaptiveVadEngine;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;

class XiaozhiVersionsIntegrationTest {

    private static StreamingLlmEngine simpleLlm() {
        return new StreamingLlmEngine() {
            @Override
            public Flow.Publisher<TelaFatiEvent> chatStream(
                    String prompt, Map<String, Object> options) {
                return FlowPublishers.of(new LlmDeltaEvent("收到。"));
            }

            @Override
            public String name() {
                return "fake-llm";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    private static StreamingTtsEngine sineTts() {
        int n = 24000 / 5; // 200ms
        short[] s = new short[n];
        for (int i = 0; i < n; i++)
            s[i] = (short) (Math.sin(2 * Math.PI * 440 * i / 24000.0) * 16000);
        byte[] pcm = Pcm16.fromShorts(s);
        return new StreamingTtsEngine() {
            @Override
            public Flow.Publisher<byte[]> synthesizeStream(
                    String text, Map<String, Object> options) {
                return FlowPublishers.of(pcm);
            }

            @Override
            public String name() {
                return "sine-tts";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public int outputSampleRate() {
                return 24000;
            }

            @Override
            public void close() {}
        };
    }

    @Test
    void v2NegotiatedByHeaderWithoutHelloVersionAndGatewayStyleFramesWork() throws Exception {
        AdaptiveVadEngine vad = new AdaptiveVadEngine(16000);
        AtomicInteger asrCalls = new AtomicInteger();
        AsrEngine asr =
                new AsrEngine() {
                    @Override
                    public String transcribe(SpeechSegment segment) {
                        assertEquals(16000, segment.sampleRate());
                        asrCalls.incrementAndGet();
                        return "版本二测试";
                    }

                    @Override
                    public String name() {
                        return "fake-asr";
                    }

                    @Override
                    public boolean isRunning() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };
        TelaFatiProperties props = new TelaFatiProperties();
        props.getCodec().setPacingMs(1);
        EngineSessionGuard guard = new EngineSessionGuard(2);
        XiaozhiWebSocketHandler handler =
                new XiaozhiWebSocketHandler(
                        vad,
                        asr,
                        simpleLlm(),
                        sineTts(),
                        props,
                        guard,
                        EmotionResolver.keywordHeuristic());

        FakeWebSocketSession dev = new FakeWebSocketSession();
        dev.headers.set("Protocol-Version", "2");
        handler.afterConnectionEstablished(dev.session);
        try {
            // hello 不带 version 键 -> 沿用握手头 Protocol-Version: 2
            handler.handleMessage(
                    dev.session,
                    new TextMessage(
                            "{\"type\":\"hello\",\"transport\":\"websocket\",\"audio_params\":{\"sample_rate\":16000}}"));

            List<WebSocketMessage<?>> initial = drainFor(dev, 300);
            Map<String, Object> serverHello = findTextJson(initial, "hello");
            assertNotNull(serverHello, "收到服务端 hello");
            assertEquals("websocket", serverHello.get("transport"));
            assertEquals(2, ((Number) serverHello.get("version")).intValue());

            handler.handleMessage(
                    dev.session,
                    new TextMessage(
                            "{\"type\":\"listen\",\"state\":\"start\",\"mode\":\"manual\"}"));

            // 先发畸形帧（极短、长度不符），连接必须保持存活并宽容忽略
            handler.handleMessage(dev.session, new BinaryMessage(new byte[] {0x00, 0x02}));
            byte[] corrupt = new byte[20];
            corrupt[15] = 100; // 声明 100 字节实际只有 4 字节 payload
            handler.handleMessage(dev.session, new BinaryMessage(corrupt));

            // 发送官方网关风格 v2 上行帧（前 8 字节全 0）17 帧 60ms Opus
            try (OpusEncoder enc = new OpusEncoder(16000, 1, 24000, 60)) {
                for (int i = 0; i < 17; i++) {
                    short[] pcm = new short[enc.frameSamples()];
                    for (int j = 0; j < pcm.length; j++) {
                        pcm[j] =
                                (short)
                                        (Math.sin(
                                                        2
                                                                * Math.PI
                                                                * 220
                                                                * (i * pcm.length + j)
                                                                / 16000.0)
                                                * 12000);
                    }
                    byte[] opus = enc.encodeShorts(pcm);
                    byte[] frame = new byte[16 + opus.length];
                    int ts = i * 60;
                    frame[8] = (byte) (ts >>> 24);
                    frame[9] = (byte) (ts >>> 16);
                    frame[10] = (byte) (ts >>> 8);
                    frame[11] = (byte) ts;
                    frame[12] = (byte) (opus.length >>> 24);
                    frame[13] = (byte) (opus.length >>> 16);
                    frame[14] = (byte) (opus.length >>> 8);
                    frame[15] = (byte) opus.length;
                    System.arraycopy(opus, 0, frame, 16, opus.length);
                    handler.handleMessage(dev.session, new BinaryMessage(frame));
                }
            }

            handler.handleMessage(
                    dev.session, new TextMessage("{\"type\":\"listen\",\"state\":\"stop\"}"));

            List<WebSocketMessage<?>> all = collectUntilTtsStop(dev, 8000);
            assertEquals(1, asrCalls.get(), "畸形帧不应触发 ASR，合法音频在手动停止后识别一次");
            List<byte[]> downPackets = new ArrayList<>();
            int ttsStart = 0, ttsStop = 0;
            boolean sttFound = false;
            for (WebSocketMessage<?> m : all) {
                if (m instanceof TextMessage tm) {
                    Map<String, Object> j = Json.parseObject(tm.getPayload());
                    if ("tts".equals(j.get("type")) && "start".equals(j.get("state"))) ttsStart++;
                    if ("tts".equals(j.get("type")) && "stop".equals(j.get("state"))) ttsStop++;
                    if ("stt".equals(j.get("type")) && "版本二测试".equals(j.get("text")))
                        sttFound = true;
                } else if (m instanceof BinaryMessage) {
                    byte[] raw = FakeWebSocketSession.binaryBytes(m);
                    assertTrue(raw.length > 16, "v2 下行帧应包含 16 字节头");
                    XiaozhiBinaryCodec.Frame f = XiaozhiBinaryCodec.decode(2, raw);
                    assertNotNull(f);
                    assertEquals(0, f.type());
                    assertEquals(raw.length - 16, f.payload().length);
                    downPackets.add(f.payload());
                }
            }
            assertTrue(sttFound);
            assertEquals(1, ttsStart);
            assertEquals(1, ttsStop);
            assertFalse(downPackets.isEmpty());

            // 下行 Opus 可正常解码
            try (OpusDecoder dec = new OpusDecoder(24000, 1)) {
                byte[] pcm = dec.decodePacket(downPackets.get(0));
                assertTrue(pcm.length > 0);
            }

            assertTrue(dev.open.get(), "异常二进制帧后连接仍保持打开");
        } finally {
            handler.afterConnectionClosed(dev.session, CloseStatus.NORMAL);
            vad.close();
        }
    }

    @Test
    void v3HelloVersionOverridesHeaderAndBinaryJsonTypeOneHandled() throws Exception {
        AdaptiveVadEngine vad = new AdaptiveVadEngine(16000);
        TelaFatiProperties props = new TelaFatiProperties();
        props.getCodec().setPacingMs(1);
        EngineSessionGuard guard = new EngineSessionGuard(2);
        XiaozhiWebSocketHandler handler =
                new XiaozhiWebSocketHandler(
                        vad,
                        new AsrEngine() {
                            @Override
                            public String transcribe(SpeechSegment segment) {
                                return "";
                            }

                            @Override
                            public String name() {
                                return "a";
                            }

                            @Override
                            public boolean isRunning() {
                                return true;
                            }

                            @Override
                            public void close() {}
                        },
                        simpleLlm(),
                        sineTts(),
                        props,
                        guard,
                        EmotionResolver.keywordHeuristic());

        FakeWebSocketSession dev = new FakeWebSocketSession();
        dev.headers.set("Protocol-Version", "2");
        handler.afterConnectionEstablished(dev.session);
        try {
            // hello 显式 version=3 覆盖握手头 2
            handler.handleMessage(
                    dev.session,
                    new TextMessage(
                            "{\"type\":\"hello\",\"version\":3,\"audio_params\":{\"sample_rate\":16000}}"));
            List<WebSocketMessage<?>> init = drainFor(dev, 300);
            Map<String, Object> sh = findTextJson(init, "hello");
            assertNotNull(sh);
            assertEquals(3, ((Number) sh.get("version")).intValue());

            // 通过 v3 type=1 JSON 二进制帧发送 listen manual start
            byte[] jsonFrame =
                    encodeBinaryJson(
                            3, "{\"type\":\"listen\",\"state\":\"start\",\"mode\":\"manual\"}");
            handler.handleMessage(dev.session, new BinaryMessage(jsonFrame));

            // 通过 v3 type=1 发送 goodbye -> 触发会话关闭并释放守卫
            byte[] byeFrame = encodeBinaryJson(3, "{\"type\":\"goodbye\",\"session_id\":\"x\"}");
            handler.handleMessage(dev.session, new BinaryMessage(byeFrame));

            long deadline = System.currentTimeMillis() + 2000;
            while (dev.open.get() && System.currentTimeMillis() < deadline) Thread.sleep(20);
            assertFalse(dev.open.get(), "goodbye 后服务端应关闭 WebSocket 会话");
            handler.afterConnectionClosed(dev.session, CloseStatus.NORMAL);
            assertTrue(guard.tryAcquire(), "goodbye 关闭后释放会话守卫");
            guard.release();
        } finally {
            vad.close();
        }
    }

    private static byte[] encodeBinaryJson(int version, String json) {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        byte[] raw = XiaozhiBinaryCodec.encodeAudio(version, payload, 0);
        if (version == 3) raw[0] = 1; // type=JSON
        return raw;
    }

    private static Map<String, Object> findTextJson(List<WebSocketMessage<?>> msgs, String type) {
        for (WebSocketMessage<?> m : msgs) {
            if (m instanceof TextMessage tm) {
                Map<String, Object> j = Json.parseObject(tm.getPayload());
                if (type.equals(j.get("type"))) return j;
            }
        }
        return null;
    }

    private static List<WebSocketMessage<?>> drainFor(FakeWebSocketSession s, long ms)
            throws InterruptedException {
        List<WebSocketMessage<?>> out = new ArrayList<>();
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            WebSocketMessage<?> m = s.sent.poll(50, TimeUnit.MILLISECONDS);
            if (m != null) out.add(m);
        }
        return out;
    }

    private static List<WebSocketMessage<?>> collectUntilTtsStop(
            FakeWebSocketSession s, long timeoutMs) throws InterruptedException {
        List<WebSocketMessage<?>> out = new ArrayList<>();
        long end = System.currentTimeMillis() + timeoutMs;
        boolean stopped = false;
        while (System.currentTimeMillis() < end && !stopped) {
            WebSocketMessage<?> m = s.sent.poll(200, TimeUnit.MILLISECONDS);
            if (m == null) continue;
            out.add(m);
            if (m instanceof TextMessage tm) {
                Map<String, Object> j = Json.parseObject(tm.getPayload());
                if ("tts".equals(j.get("type")) && "stop".equals(j.get("state"))) stopped = true;
            }
        }
        assertTrue(stopped, "超时前收到 tts stop");
        return out;
    }
}
