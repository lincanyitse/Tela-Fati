package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.codec.OpusDecoder;
import io.github.lincanyitse.telafati.codec.OpusEncoder;
import io.github.lincanyitse.telafati.codec.ResampleBackend;
import io.github.lincanyitse.telafati.event.LlmDeltaEvent;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.starter.realtime.RealtimeWebSocketHandler;
import io.github.lincanyitse.telafati.starter.support.FakeWebSocketSession;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiWebSocketHandler;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.AdaptiveVadEngine;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

class ServerHandlersIntegrationTest {

    private static StreamingLlmEngine fakeLlm(String reply, List<Map<String, Object>> captured) {
        return new StreamingLlmEngine() {
            @Override
            public Flow.Publisher<TelaFatiEvent> chatStream(
                    String prompt, Map<String, Object> options) {
                captured.add(options);
                return FlowPublishers.of(new LlmDeltaEvent(reply));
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

    private static StreamingTtsEngine pcmSineTts(int sampleRate, double seconds, double hz) {
        int n = (int) (sampleRate * seconds);
        short[] s = new short[n];
        for (int i = 0; i < n; i++)
            s[i] = (short) (Math.sin(2 * Math.PI * hz * i / sampleRate) * 0.5 * 32767);
        byte[] pcm = Pcm16.fromShorts(s);
        return new StreamingTtsEngine() {
            @Override
            public Flow.Publisher<byte[]> synthesizeStream(
                    String text, Map<String, Object> options) {
                return subscriber -> {
                    subscriber.onSubscribe(
                            new Flow.Subscription() {
                                @Override
                                public void request(long n) {
                                    subscriber.onNext(pcm);
                                    subscriber.onComplete();
                                }

                                @Override
                                public void cancel() {}
                            });
                };
            }

            @Override
            public String name() {
                return "pcm-sine-tts";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public int outputSampleRate() {
                return sampleRate;
            }

            @Override
            public void close() {}
        };
    }

    @Test
    void realtimeEndToEndWithAdaptiveVadLibsoxrAndAuthGuard() throws Exception {
        AdaptiveVadEngine vad = new AdaptiveVadEngine(16000);
        AsrEngine asr =
                new AsrEngine() {
                    @Override
                    public String transcribe(SpeechSegment segment) {
                        return "你好小智";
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
        List<Map<String, Object>> llmCalls = new CopyOnWriteArrayList<>();
        StreamingLlmEngine llm = fakeLlm("你好，我是 Tela Fati。", llmCalls);
        StreamingTtsEngine tts = pcmSineTts(24000, 0.4, 330);

        EngineSessionGuard guard = new EngineSessionGuard(1);
        RealtimeWebSocketHandler handler =
                new RealtimeWebSocketHandler(
                        vad, asr, llm, tts, "secret-key", "tela-fati", guard, ResampleBackend.AUTO);

        // 1) 鉴权失败拒绝且不占守卫
        FakeWebSocketSession badAuth = new FakeWebSocketSession();
        handler.afterConnectionEstablished(badAuth.session);
        assertFalse(badAuth.open.get());
        assertEquals(CloseStatus.POLICY_VIOLATION, badAuth.closeStatus.get());

        // 2) 正常连接
        FakeWebSocketSession client = new FakeWebSocketSession();
        client.headers.set("Authorization", "Bearer secret-key");
        handler.afterConnectionEstablished(client.session);
        assertTrue(client.open.get());
        List<String> early =
                client.awaitTexts(
                        list -> list.stream().anyMatch(s -> s.contains("session.created")), 2000);
        assertFalse(early.isEmpty());

        // 3) 第三个连接因单会话守卫被拒；关闭被拒连接不得释放守卫
        FakeWebSocketSession second = new FakeWebSocketSession();
        second.headers.set("Authorization", "Bearer secret-key");
        handler.afterConnectionEstablished(second.session);
        assertFalse(second.open.get());
        assertEquals(CloseStatus.SERVICE_OVERLOAD, second.closeStatus.get());
        handler.afterConnectionClosed(second.session, CloseStatus.SERVICE_OVERLOAD);

        FakeWebSocketSession stillBlocked = new FakeWebSocketSession();
        stillBlocked.headers.set("Authorization", "Bearer secret-key");
        handler.afterConnectionEstablished(stillBlocked.session);
        assertFalse(stillBlocked.open.get(), "被拒第二连接关闭后不得释放会话守卫");

        // 4) session.update 更新 system 提示；发送 24kHz 语音+静音触发 libsoxr 重采样 + AdaptiveVAD 切句 -> ASR ->
        // LLM -> TTS
        handler.handleMessage(
                client.session,
                new TextMessage(
                        "{\"type\":\"session.update\",\"session\":{\"instructions\":\"你是测试助手\"}}"));

        byte[] pcm24Speech = sine24k(440, 800);
        byte[] pcm24Silence = new byte[24000 * 2]; // 1s 静音触发语句结束
        sendBase64Append(handler, client.session, pcm24Speech, 960);
        sendBase64Append(handler, client.session, pcm24Silence, 960);

        List<String> events =
                client.awaitTexts(
                        list -> list.stream().anyMatch(s -> s.contains("\"response.done\"")),
                        15000);
        String joined = String.join("\n", events);
        assertTrue(joined.contains("session.updated"), "收到 session.updated");
        assertTrue(joined.contains("speech_started"), "收到 speech_started: " + joined);
        assertTrue(joined.contains("speech_stopped"), "收到 speech_stopped");
        assertTrue(joined.contains("你好小智"), "收到 ASR 转写结果");
        assertTrue(joined.contains("response.created"), "收到 response.created");
        assertTrue(joined.contains("response.output_audio.delta"), "收到音频 delta");
        assertTrue(joined.contains("\"status\":\"completed\""), "收到完成的 response.done: " + joined);
        assertEquals(
                "你是测试助手", llmCalls.get(0).get("system"), "session.update 的 instructions 注入 LLM");

        handler.afterConnectionClosed(client.session, CloseStatus.NORMAL);

        // 守卫释放后可重新连接
        FakeWebSocketSession reconnect = new FakeWebSocketSession();
        reconnect.headers.set("Authorization", "Bearer secret-key");
        handler.afterConnectionEstablished(reconnect.session);
        assertTrue(reconnect.open.get(), "前一会话关闭后新会话可以连接");
        handler.afterConnectionClosed(reconnect.session, CloseStatus.NORMAL);
        vad.close();
    }

    @Test
    void xiaozhiManualModeOpusRoundTripAndStartStopPairing() throws Exception {
        AsrEngine asr =
                new AsrEngine() {
                    @Override
                    public String transcribe(SpeechSegment segment) {
                        assertEquals(16000, segment.sampleRate());
                        assertTrue(segment.pcm().length > 8000, "manual 解码后应有充足 PCM 音频");
                        return "打开台灯";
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
        List<Map<String, Object>> llmCalls = new ArrayList<>();
        StreamingLlmEngine llm = fakeLlm("好的，已为你打开台灯。", llmCalls);
        StreamingTtsEngine tts =
                pcmSineTts(44100, 0.5, 440); // 故意用 44.1k TTS 测试服务端重采样到 24k 再编码 Opus
        TelaFatiProperties props = new TelaFatiProperties();
        props.getCodec().setPacingMs(2); // 测试加速节奏，不傻等 55ms
        props.getCodec().setDownlinkBitrate(32000);

        EngineSessionGuard guard = new EngineSessionGuard(1);
        XiaozhiWebSocketHandler handler =
                new XiaozhiWebSocketHandler(
                        new AdaptiveVadEngine(16000),
                        asr,
                        llm,
                        tts,
                        props,
                        guard,
                        EmotionResolver.keywordHeuristic());

        FakeWebSocketSession device = new FakeWebSocketSession();
        device.headers.set("Device-Id", "AA:BB:CC:DD:EE:FF");
        handler.afterConnectionEstablished(device.session);

        handler.handleMessage(
                device.session,
                new TextMessage(
                        "{\"type\":\"hello\",\"version\":1,\"audio_params\":{\"sample_rate\":16000,\"channels\":1,\"frame_duration\":60}}"));
        handler.handleMessage(
                device.session,
                new TextMessage("{\"type\":\"listen\",\"state\":\"start\",\"mode\":\"manual\"}"));

        // 设备上行：用自研 OpusEncoder 16kHz 60ms 编码约 1 秒语音包
        try (OpusEncoder uplink = new OpusEncoder(16000, 1, 24000, 60)) {
            for (int i = 0; i < 17; i++) {
                short[] pcm = new short[uplink.frameSamples()];
                for (int j = 0; j < pcm.length; j++)
                    pcm[j] =
                            (short)
                                    (Math.sin(2 * Math.PI * 220 * (i * pcm.length + j) / 16000.0)
                                            * 0.4
                                            * 32767);
                byte[] pkt = uplink.encodeShorts(pcm);
                handler.handleMessage(device.session, new BinaryMessage(pkt));
            }
        }
        handler.handleMessage(
                device.session, new TextMessage("{\"type\":\"listen\",\"state\":\"stop\"}"));

        // 收集下行直到 tts stop
        List<Map<String, Object>> texts = new ArrayList<>();
        List<byte[]> opusDownPackets = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 10000;
        boolean gotStop = false;
        while (System.currentTimeMillis() < deadline && !gotStop) {
            WebSocketMessage<?> msg = device.sent.poll(200, TimeUnit.MILLISECONDS);
            if (msg == null) continue;
            if (msg instanceof TextMessage tm) {
                Map<String, Object> m = Json.parseObject(tm.getPayload());
                texts.add(m);
                if ("tts".equals(m.get("type")) && "stop".equals(m.get("state"))) gotStop = true;
            } else if (msg instanceof BinaryMessage) {
                opusDownPackets.add(FakeWebSocketSession.binaryBytes(msg));
            }
        }
        assertTrue(gotStop, "应收到 tts stop");
        long ttsStarts =
                texts.stream()
                        .filter(m -> "tts".equals(m.get("type")) && "start".equals(m.get("state")))
                        .count();
        long ttsStops =
                texts.stream()
                        .filter(m -> "tts".equals(m.get("type")) && "stop".equals(m.get("state")))
                        .count();
        assertEquals(1, ttsStarts);
        assertEquals(1, ttsStops);
        assertTrue(
                texts.stream()
                        .anyMatch(
                                m -> "stt".equals(m.get("type")) && "打开台灯".equals(m.get("text"))));
        assertTrue(
                texts.stream()
                        .anyMatch(m -> "llm".equals(m.get("type")) && m.get("emotion") != null));
        assertTrue(opusDownPackets.size() >= 5, "下行应有多个 Opus 包，实际 " + opusDownPackets.size());

        // 验证每个下行二进制包都是合法的 24kHz 60ms Opus（2880B PCM/帧）
        int totalDecodedBytes = 0;
        long energySum = 0;
        try (OpusDecoder dec = new OpusDecoder(24000, 1)) {
            for (byte[] p : opusDownPackets) {
                byte[] pcm = dec.decodePacket(p);
                assertEquals(24000 * 60 / 1000 * 2, pcm.length, "每包解码应为 60ms 24kHz PCM = 2880 字节");
                totalDecodedBytes += pcm.length;
                for (int i = 0; i < pcm.length; i += 2) {
                    int v = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
                    energySum += (long) v * v;
                }
            }
        }
        assertTrue(totalDecodedBytes >= 24000, "0.5s 下行 PCM 至少 24000 字节，实际 " + totalDecodedBytes);
        double rms = Math.sqrt(energySum / (double) (totalDecodedBytes / 2)) / 32768.0;
        assertTrue(rms > 0.1, "下行 Opus 解码应有语音能量（重采样+Opus往返后），rms=" + rms);

        handler.afterConnectionClosed(device.session, CloseStatus.NORMAL);
        assertTrue(guard.tryAcquire(), "连接关闭后释放会话守卫");
        guard.release();
    }

    private static void sendBase64Append(
            RealtimeWebSocketHandler handler, WebSocketSession session, byte[] pcm, int step)
            throws Exception {
        for (int off = 0; off < pcm.length; off += step) {
            int end = Math.min(pcm.length, off + step);
            String b64 = Base64.getEncoder().encodeToString(Arrays.copyOfRange(pcm, off, end));
            handler.handleMessage(
                    session,
                    new TextMessage(
                            "{\"type\":\"input_audio_buffer.append\",\"audio\":\"" + b64 + "\"}"));
        }
    }

    private static byte[] sine24k(double hz, int ms) {
        int n = 24000 * ms / 1000;
        short[] s = new short[n];
        for (int i = 0; i < n; i++)
            s[i] = (short) (Math.sin(2 * Math.PI * hz * i / 24000.0) * 0.4 * 32767);
        return Pcm16.fromShorts(s);
    }
}
