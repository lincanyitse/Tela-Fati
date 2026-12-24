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
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiMqttGateway;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.AdaptiveVadEngine;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * MQTT + UDP 端到端集成测试：测试端全部用独立手写的 MQTT 3.1.1 原始字节帧与独立 JCE AES/CTR/NoPadding 实现模拟 ESP32 固件， 不复用项目里的
 * MqttClient 或 XiaozhiUdpCodec，避免自证循环。
 */
class XiaozhiMqttUdpGatewayTest {

    private XiaozhiMqttGateway gateway;
    private AdaptiveVadEngine vad;
    private final List<Socket> openSockets = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Socket s : openSockets) {
            try {
                s.close();
            } catch (IOException ignored) {
                // 测试清理忽略
            }
        }
        if (gateway != null) gateway.close();
        if (vad != null) vad.close();
    }

    @Test
    void endToEndMqttUdpOpusConversationWithIndependentCryptoAndRawMqtt() throws Exception {
        TelaFatiProperties props = new TelaFatiProperties();
        props.getCodec().setPacingMs(1);
        props.getCodec().setDownlinkBitrate(32000);
        TelaFatiProperties.Mqtt m = props.getXiaozhi().getMqtt();
        m.setEnabled(true);
        m.setBindAddress("127.0.0.1");
        m.setPort(0);
        m.setUdpPort(0);
        m.setPublicHost("127.0.0.1");
        m.setUsername("device-user");
        m.setPassword("device-pass");

        vad = new AdaptiveVadEngine(16000);
        AtomicInteger asrCount = new AtomicInteger();
        AsrEngine asr =
                new AsrEngine() {
                    @Override
                    public String transcribe(SpeechSegment segment) {
                        assertEquals(16000, segment.sampleRate());
                        assertTrue(segment.pcm().length > 5000, "ASR 收到解码后的非空 PCM");
                        asrCount.incrementAndGet();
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
        StreamingLlmEngine llm =
                new StreamingLlmEngine() {
                    @Override
                    public Flow.Publisher<TelaFatiEvent> chatStream(
                            String prompt, Map<String, Object> options) {
                        assertEquals("打开台灯", prompt);
                        return FlowPublishers.of(new LlmDeltaEvent("好的，马上打开。"));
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

        int sineLen = 24000 / 5;
        short[] sin = new short[sineLen];
        for (int i = 0; i < sineLen; i++)
            sin[i] = (short) (Math.sin(2 * Math.PI * 440 * i / 24000.0) * 14000);
        byte[] ttsPcm = Pcm16.fromShorts(sin);
        StreamingTtsEngine tts =
                new StreamingTtsEngine() {
                    @Override
                    public Flow.Publisher<byte[]> synthesizeStream(
                            String text, Map<String, Object> options) {
                        return FlowPublishers.of(ttsPcm);
                    }

                    @Override
                    public String name() {
                        return "fake-tts";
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

        EngineSessionGuard guard = new EngineSessionGuard(1);
        gateway =
                new XiaozhiMqttGateway(
                        vad, asr, llm, tts, props, guard, EmotionResolver.keywordHeuristic(), null);
        gateway.start();

        // 1) 错误密码 CONNECT 被拒并收到原始字节 20 02 00 04
        try (Socket bad = rawSocket(gateway.mqttPort())) {
            sendRaw(bad.getOutputStream(), 0x10, connectBody("bad-c", "device-user", "wrong-pass"));
            byte[] connAckBad = readN(bad.getInputStream(), 4);
            assertArrayEquals(new byte[] {0x20, 0x02, 0x00, 0x04}, connAckBad);
        }

        // 2) 正确凭据 CONNECT 成功（clientId 为官方 OTA 格式，含 mac 下划线）
        String clientId = "GID_default@@@11_22_33_44_55_66@@@test-uuid-1";
        Socket mqtt = rawSocket(gateway.mqttPort());
        InputStream in = mqtt.getInputStream();
        OutputStream out = mqtt.getOutputStream();
        sendRaw(out, 0x10, connectBody(clientId, "device-user", "device-pass"));
        assertArrayEquals(new byte[] {0x20, 0x02, 0x00, 0x00}, readN(in, 4));

        // 订阅下行 topic 并检查 SUBACK 帧
        sendRaw(out, 0x82, subscribeBody(1, "devices/p2p/11_22_33_44_55_66"));
        RawFrame subAck = readFrame(in, 2000);
        assertEquals(0x90, subAck.firstByte() & 0xFF);
        assertEquals(3, subAck.body().length);

        // PINGREQ / PINGRESP 心跳保活
        sendRaw(out, 0xC0, new byte[0]);
        assertArrayEquals(new byte[] {(byte) 0xD0, 0x00}, readN(in, 2));

        // 3) 发送 MQTT hello（version=3, transport=udp），读取下行 PUBLISH UDP 参数
        String helloJson =
                "{\"type\":\"hello\",\"version\":3,\"transport\":\"udp\",\"features\":{\"mcp\":true},\"audio_params\":{\"format\":\"opus\",\"sample_rate\":16000,\"channels\":1,\"frame_duration\":60}}";
        sendRaw(out, 0x30, publishBody("device-server", helloJson));

        Map<String, Object> serverHello =
                awaitMqttJson(in, m1 -> "hello".equals(m1.get("type")), 3000);
        assertNotNull(serverHello, "收到 MQTT 下行 hello JSON");
        assertEquals("udp", serverHello.get("transport"));
        assertEquals(3, ((Number) serverHello.get("version")).intValue());
        String sessionId = (String) serverHello.get("session_id");
        assertNotNull(sessionId);
        Map<String, Object> udpObj = Json.asObject(serverHello.get("udp"));
        assertEquals("127.0.0.1", udpObj.get("server"));
        assertEquals(gateway.udpPort(), ((Number) udpObj.get("port")).intValue());
        assertEquals("aes-128-ctr", udpObj.get("encryption"));
        byte[] key = hexToBytes((String) udpObj.get("key"));
        byte[] nonce = hexToBytes((String) udpObj.get("nonce"));
        assertEquals(16, key.length);
        assertEquals(16, nonce.length);
        assertEquals(0x01, nonce[0] & 0xFF);
        int ssrc = ByteBuffer.wrap(nonce).order(ByteOrder.BIG_ENDIAN).getInt(4);

        // 4) 发 listen start manual，随后通过 UDP 发送 18 个加密 Opus 包
        sendRaw(
                out,
                0x30,
                publishBody(
                        "device-server",
                        "{\"type\":\"listen\",\"state\":\"start\",\"mode\":\"manual\",\"session_id\":\""
                                + sessionId
                                + "\"}"));

        try (DatagramSocket udp = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            udp.setSoTimeout(300);
            InetAddress gwAddr = InetAddress.getByName("127.0.0.1");

            try (OpusEncoder enc = new OpusEncoder(16000, 1, 24000, 60)) {
                for (int i = 1; i <= 18; i++) {
                    short[] pcm = new short[enc.frameSamples()];
                    for (int j = 0; j < pcm.length; j++) {
                        pcm[j] =
                                (short)
                                        (Math.sin(
                                                        2
                                                                * Math.PI
                                                                * 220
                                                                * ((i - 1) * pcm.length + j)
                                                                / 16000.0)
                                                * 12000);
                    }
                    byte[] opus = enc.encodeShorts(pcm);
                    byte[] encrypted = independentEncrypt(key, ssrc, (i - 1) * 60, i, opus);
                    udp.send(
                            new DatagramPacket(
                                    encrypted, encrypted.length, gwAddr, gateway.udpPort()));
                    Thread.sleep(2);
                }
            }

            // 发 listen stop 触发手动 ASR -> LLM -> TTS
            sendRaw(
                    out,
                    0x30,
                    publishBody(
                            "device-server",
                            "{\"type\":\"listen\",\"state\":\"stop\",\"mode\":\"manual\",\"session_id\":\""
                                    + sessionId
                                    + "\"}"));

            List<Map<String, Object>> jsons = new ArrayList<>();
            long deadline = System.currentTimeMillis() + 8000;
            boolean gotTtsStop = false;
            while (System.currentTimeMillis() < deadline && !gotTtsStop) {
                Map<String, Object> j = tryReadMqttJson(in, 200);
                if (j != null) {
                    jsons.add(j);
                    if ("tts".equals(j.get("type")) && "stop".equals(j.get("state")))
                        gotTtsStop = true;
                }
            }
            assertTrue(gotTtsStop, "MQTT 收到 tts stop: " + jsons);
            assertTrue(
                    jsons.stream()
                            .anyMatch(j ->
                                    "stt".equals(j.get("type")) && "打开台灯".equals(j.get("text"))));
            assertTrue(jsons.stream().anyMatch(j -> "llm".equals(j.get("type"))));
            long starts =
                    jsons.stream()
                            .filter(j ->
                                    "tts".equals(j.get("type")) && "start".equals(j.get("state")))
                            .count();
            long stops =
                    jsons.stream()
                            .filter(j ->
                                    "tts".equals(j.get("type")) && "stop".equals(j.get("state")))
                            .count();
            assertEquals(1, starts);
            assertEquals(1, stops);
            assertEquals(1, asrCount.get());

            // 收集并独立解密服务端通过 UDP 发来的 TTS Opus 音频
            List<byte[]> downOpus = new ArrayList<>();
            List<Integer> seqs = new ArrayList<>();
            long udpDeadline = System.currentTimeMillis() + 1500;
            while (System.currentTimeMillis() < udpDeadline) {
                DatagramPacket dp = new DatagramPacket(new byte[65536], 65536);
                try {
                    udp.receive(dp);
                } catch (SocketTimeoutException e) {
                    break;
                }
                byte[] datagram = Arrays.copyOf(dp.getData(), dp.getLength());
                // 校验包头字段
                assertEquals(0x01, datagram[0] & 0xFF);
                int lenField = ((datagram[2] & 0xFF) << 8) | (datagram[3] & 0xFF);
                assertEquals(datagram.length - 16, lenField);
                int seq = ByteBuffer.wrap(datagram).order(ByteOrder.BIG_ENDIAN).getInt(12);
                seqs.add(seq);
                downOpus.add(independentDecrypt(key, datagram));
            }
            assertFalse(downOpus.isEmpty(), "收到服务端经 UDP 下发的加密音频");
            assertEquals(1, seqs.get(0).intValue(), "下行 UDP 序列号从 1 开始递增");
            for (int i = 1; i < seqs.size(); i++) {
                assertTrue(seqs.get(i) > seqs.get(i - 1), "UDP sequence 单调递增");
            }

            long totalPcmBytes = 0;
            double energy = 0;
            try (OpusDecoder dec = new OpusDecoder(24000, 1)) {
                for (byte[] op : downOpus) {
                    byte[] pcm = dec.decodePacket(op);
                    totalPcmBytes += pcm.length;
                    for (int k = 0; k + 1 < pcm.length; k += 2) {
                        int v = (short) ((pcm[k] & 0xFF) | (pcm[k + 1] << 8));
                        energy += (double) v * v;
                    }
                }
            }
            assertTrue(totalPcmBytes >= 9000, "下行解密 Opus 解出足够 PCM 字节: " + totalPcmBytes);
            double rms = Math.sqrt(energy / (totalPcmBytes / 2.0)) / 32768.0;
            assertTrue(rms > 0.05, "下行 Opus 有音频能量 rms=" + rms);

            // 5) 重放 seq=1 与畸形 UDP 包不会击垮网关
            byte[] replay = independentEncrypt(key, ssrc, 0, 1, new byte[] {0x78, 0x01});
            udp.send(new DatagramPacket(replay, replay.length, gwAddr, gateway.udpPort()));
            udp.send(new DatagramPacket(new byte[] {1, 2, 3}, 3, gwAddr, gateway.udpPort()));
            sendRaw(out, 0xC0, new byte[0]);
            assertArrayEquals(new byte[] {(byte) 0xD0, 0x00}, readN(in, 2));

            // 会话活动期间 guard 满（唯一 permit 被占用）
            assertFalse(guard.tryAcquire(), "会话期间守卫被占用");

            // 6) 设备发送 goodbye -> 会话关闭并释放守卫，且服务端不回发 goodbye（防乒乓）
            sendRaw(
                    out,
                    0x30,
                    publishBody(
                            "device-server",
                            "{\"type\":\"goodbye\",\"session_id\":\"" + sessionId + "\"}"));
            long gDeadline = System.currentTimeMillis() + 2000;
            boolean released = false;
            while (System.currentTimeMillis() < gDeadline) {
                if (guard.tryAcquire()) {
                    released = true;
                    guard.release();
                    break;
                }
                Thread.sleep(20);
            }
            assertTrue(released, "goodbye 后释放会话守卫");

            // 确认 300ms 内未收到任何 MQTT 下行 goodbye 文本
            long quietDeadline = System.currentTimeMillis() + 300;
            while (System.currentTimeMillis() < quietDeadline) {
                Map<String, Object> extra = tryReadMqttJson(in, 100);
                if (extra != null) {
                    assertNotEquals("goodbye", extra.get("type"), "收到设备 goodbye 后服务端不得回发 goodbye");
                }
            }
        }

        // 会话已结束，close 幂等
        gateway.stop();
        gateway.stop();
    }

    @Test
    void mqttTcpDisconnectCleansUpSessionAndGuard() throws Exception {
        TelaFatiProperties props = new TelaFatiProperties();
        TelaFatiProperties.Mqtt m = props.getXiaozhi().getMqtt();
        m.setBindAddress("127.0.0.1");
        m.setPort(0);
        m.setUdpPort(0);
        m.setPublicHost("127.0.0.1");

        vad = new AdaptiveVadEngine(16000);
        EngineSessionGuard guard = new EngineSessionGuard(1);
        gateway =
                new XiaozhiMqttGateway(
                        vad,
                        stubAsr(),
                        stubLlm(),
                        stubTts(),
                        props,
                        guard,
                        EmotionResolver.keywordHeuristic(),
                        null);
        gateway.start();

        Socket mqtt = rawSocket(gateway.mqttPort());
        sendRaw(
                mqtt.getOutputStream(),
                0x10,
                connectBody("GID_x@@@aa_bb_cc_dd_ee_ff@@@u", null, null));
        assertArrayEquals(new byte[] {0x20, 0x02, 0x00, 0x00}, readN(mqtt.getInputStream(), 4));
        sendRaw(
                mqtt.getOutputStream(),
                0x30,
                publishBody(
                        "device-server",
                        "{\"type\":\"hello\",\"version\":3,\"transport\":\"udp\"}"));
        Map<String, Object> sh =
                awaitMqttJson(mqtt.getInputStream(), j -> "hello".equals(j.get("type")), 3000);
        assertNotNull(sh);
        assertFalse(guard.tryAcquire(), "hello 建立会话后占用 guard");

        // 直接关闭 MQTT TCP 连接（不发送 goodbye）
        mqtt.close();
        long deadline = System.currentTimeMillis() + 2000;
        boolean released = false;
        while (System.currentTimeMillis() < deadline) {
            if (guard.tryAcquire()) {
                released = true;
                guard.release();
                break;
            }
            Thread.sleep(20);
        }
        assertTrue(released, "MQTT TCP 断开后释放 xiaozhi 会话守卫");
    }

    // ---------------- 独立原始 MQTT 帧工具（不使用项目 MqttClient/MqttPacketCodec） ----------------

    private record RawFrame(int firstByte, byte[] body) {}

    private static Socket rawSocket(int port) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setTcpNoDelay(true);
        s.setSoTimeout(4000);
        return s;
    }

    private static byte[] connectBody(String clientId, String username, String password)
            throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU16Bytes(b, "MQTT".getBytes(StandardCharsets.UTF_8));
        b.write(4); // MQTT 3.1.1 level 4
        int flags = 0x02; // clean session
        if (username != null) flags |= 0x80;
        if (password != null) flags |= 0x40;
        b.write(flags);
        b.write(0);
        b.write(60); // keepalive 60
        writeU16Bytes(b, clientId.getBytes(StandardCharsets.UTF_8));
        if (username != null) writeU16Bytes(b, username.getBytes(StandardCharsets.UTF_8));
        if (password != null) writeU16Bytes(b, password.getBytes(StandardCharsets.UTF_8));
        return b.toByteArray();
    }

    private static byte[] subscribeBody(int packetId, String filter) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write((packetId >>> 8) & 0xFF);
        b.write(packetId & 0xFF);
        writeU16Bytes(b, filter.getBytes(StandardCharsets.UTF_8));
        b.write(0); // QoS 0
        return b.toByteArray();
    }

    private static byte[] publishBody(String topic, String jsonPayload) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU16Bytes(b, topic.getBytes(StandardCharsets.UTF_8));
        byte[] data = jsonPayload.getBytes(StandardCharsets.UTF_8);
        b.write(data, 0, data.length);
        return b.toByteArray();
    }

    private static void writeU16Bytes(ByteArrayOutputStream b, byte[] data) {
        b.write((data.length >>> 8) & 0xFF);
        b.write(data.length & 0xFF);
        b.write(data, 0, data.length);
    }

    private static void sendRaw(OutputStream out, int firstByte, byte[] body) throws IOException {
        ByteArrayOutputStream pkt = new ByteArrayOutputStream();
        pkt.write(firstByte);
        int len = body.length;
        do {
            int digit = len % 128;
            len /= 128;
            if (len > 0) digit |= 0x80;
            pkt.write(digit);
        } while (len > 0);
        pkt.write(body, 0, body.length);
        out.write(pkt.toByteArray());
        out.flush();
    }

    private static RawFrame readFrame(InputStream in, int timeoutMs) throws IOException {
        return readFrameWithSocket(in, timeoutMs);
    }

    // InputStream 无法直接改 SoTimeout：调用方 Socket 已设默认超时，这里使用带 deadline 的循环读（配合 BufferedInput 不必要）
    private static RawFrame readFrameWithSocket(InputStream in, int timeoutMs) throws IOException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (true) {
            try {
                return readOneBlocking(in);
            } catch (SocketTimeoutException e) {
                if (System.currentTimeMillis() >= end) throw e;
            }
        }
    }

    private static RawFrame readOneBlocking(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) throw new IOException("MQTT 流 EOF");
        int mult = 1, rem = 0, digit;
        do {
            int b = in.read();
            if (b < 0) throw new IOException("remaining length EOF");
            digit = b & 0xFF;
            rem += (digit & 0x7F) * mult;
            mult *= 128;
        } while ((digit & 0x80) != 0);
        byte[] body = readN(in, rem);
        return new RawFrame(first, body);
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("EOF reading bytes");
            off += r;
        }
        return buf;
    }

    private static Map<String, Object> awaitMqttJson(
            InputStream in, Predicate<Map<String, Object>> pred, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            Map<String, Object> j =
                    tryReadMqttJson(in, (int) Math.min(300, end - System.currentTimeMillis()));
            if (j != null && pred.test(j)) return j;
        }
        return null;
    }

    private static Map<String, Object> tryReadMqttJson(InputStream in, int timeoutMs)
            throws IOException {
        try {
            RawFrame f = readFrame(in, timeoutMs);
            if ((f.firstByte() & 0xF0) != 0x30) return null; // 非 PUBLISH 忽略
            byte[] body = f.body();
            int topicLen = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
            int offset = 2 + topicLen;
            if (offset > body.length) return null;
            String json = new String(body, offset, body.length - offset, StandardCharsets.UTF_8);
            return Json.tryParseObject(json);
        } catch (SocketTimeoutException e) {
            return null;
        }
    }

    private static byte[] independentEncrypt(byte[] key, int ssrc, int ts, int seq, byte[] plain)
            throws Exception {
        byte[] header = new byte[16];
        ByteBuffer.wrap(header)
                .order(ByteOrder.BIG_ENDIAN)
                .put(0, (byte) 1)
                .putShort(2, (short) plain.length)
                .putInt(4, ssrc)
                .putInt(8, ts)
                .putInt(12, seq);
        Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(header));
        byte[] enc = c.doFinal(plain);
        byte[] out = new byte[16 + enc.length];
        System.arraycopy(header, 0, out, 0, 16);
        System.arraycopy(enc, 0, out, 16, enc.length);
        return out;
    }

    private static byte[] independentDecrypt(byte[] key, byte[] datagram) throws Exception {
        byte[] header = Arrays.copyOf(datagram, 16);
        Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(header));
        return c.doFinal(datagram, 16, datagram.length - 16);
    }

    private static byte[] hexToBytes(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    private static AsrEngine stubAsr() {
        return new AsrEngine() {
            @Override
            public String transcribe(SpeechSegment segment) {
                return "";
            }

            @Override
            public String name() {
                return "s";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    private static StreamingLlmEngine stubLlm() {
        return new StreamingLlmEngine() {
            @Override
            public Flow.Publisher<TelaFatiEvent> chatStream(
                    String prompt, Map<String, Object> options) {
                return FlowPublishers.of();
            }

            @Override
            public String name() {
                return "l";
            }

            @Override
            public boolean isRunning() {
                return true;
            }

            @Override
            public void close() {}
        };
    }

    private static StreamingTtsEngine stubTts() {
        return new StreamingTtsEngine() {
            @Override
            public Flow.Publisher<byte[]> synthesizeStream(
                    String text, Map<String, Object> options) {
                return FlowPublishers.of();
            }

            @Override
            public String name() {
                return "t";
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
}
