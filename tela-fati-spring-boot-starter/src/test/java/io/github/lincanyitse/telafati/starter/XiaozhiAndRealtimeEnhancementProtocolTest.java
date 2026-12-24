package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.starter.realtime.RealtimeServerProtocol;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiBinaryCodec;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiProtocol;
import io.github.lincanyitse.telafati.starter.xiaozhi.XiaozhiUdpCodec;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class XiaozhiAndRealtimeEnhancementProtocolTest {

    @Test
    void xiaozhiV2AndV3BinaryFramingExactLayouts() {
        byte[] opus = new byte[] {0x11, 0x22, 0x33, 0x44};

        byte[] v1 = XiaozhiBinaryCodec.encodeAudio(1, opus, 123);
        assertSame(opus, v1);
        assertArrayEquals(opus, XiaozhiBinaryCodec.decode(1, v1).payload());

        byte[] v2 = XiaozhiBinaryCodec.encodeAudio(2, opus, 0x01020304);
        assertEquals(20, v2.length);
        assertEquals(2, ((v2[0] & 0xFF) << 8) | (v2[1] & 0xFF));
        assertEquals(0, ((v2[2] & 0xFF) << 8) | (v2[3] & 0xFF)); // type=OPUS
        assertEquals(0, v2[4] & 0xFF); // reserved 字节为 0
        assertEquals(
                0x01020304,
                ((v2[8] & 0xFF) << 24)
                        | ((v2[9] & 0xFF) << 16)
                        | ((v2[10] & 0xFF) << 8)
                        | (v2[11] & 0xFF));
        assertEquals(
                4,
                ((v2[12] & 0xFF) << 24)
                        | ((v2[13] & 0xFF) << 16)
                        | ((v2[14] & 0xFF) << 8)
                        | (v2[15] & 0xFF));
        XiaozhiBinaryCodec.Frame f2 = XiaozhiBinaryCodec.decode(2, v2);
        assertEquals(0x01020304, f2.timestamp());
        assertArrayEquals(opus, f2.payload());

        // 官方网关桥接帧：前 8 字节全 0（version=0, type=0, reserved=0），仅填 timestamp 和 length
        byte[] gatewayFrame = new byte[16 + opus.length];
        gatewayFrame[8] = 0x00;
        gatewayFrame[9] = 0x00;
        gatewayFrame[10] = 0x00;
        gatewayFrame[11] = 60;
        gatewayFrame[12] = 0;
        gatewayFrame[13] = 0;
        gatewayFrame[14] = 0;
        gatewayFrame[15] = 4;
        System.arraycopy(opus, 0, gatewayFrame, 16, opus.length);
        XiaozhiBinaryCodec.Frame decodedGw = XiaozhiBinaryCodec.decode(2, gatewayFrame);
        assertNotNull(decodedGw);
        assertEquals(60, decodedGw.timestamp());
        assertArrayEquals(opus, decodedGw.payload());

        byte[] v3 = XiaozhiBinaryCodec.encodeAudio(3, opus, 999);
        assertEquals(8, v3.length);
        assertEquals(0, v3[0] & 0xFF);
        assertEquals(4, ((v3[2] & 0xFF) << 8) | (v3[3] & 0xFF));
        XiaozhiBinaryCodec.Frame f3 = XiaozhiBinaryCodec.decode(3, v3);
        assertEquals(0, f3.timestamp());
        assertArrayEquals(opus, f3.payload());
    }

    @Test
    void xiaozhiBinaryMalformedFramesToleratedAndJsonTypeHandled() {
        assertNull(XiaozhiBinaryCodec.decode(2, new byte[15]));
        assertNull(XiaozhiBinaryCodec.decode(3, new byte[3]));
        assertNull(XiaozhiBinaryCodec.decode(1, new byte[0]));

        byte[] badV2Size = new byte[20];
        badV2Size[12] = (byte) 0xFF;
        badV2Size[13] = (byte) 0xFF;
        badV2Size[14] = (byte) 0xFF;
        badV2Size[15] = (byte) 0xFF; // uint32 最大值 -> 防 int 溢出测试
        assertNull(XiaozhiBinaryCodec.decode(2, badV2Size));

        byte[] badV2Type = XiaozhiBinaryCodec.encodeAudio(2, new byte[] {1}, 0);
        badV2Type[3] = 9; // type = 9 非法
        assertNull(XiaozhiBinaryCodec.decode(2, badV2Type));

        byte[] oversizedV3Payload = new byte[6];
        oversizedV3Payload[2] = 0x10;
        oversizedV3Payload[3] = 0x00; // 声明 4096 字节实际仅 2 字节
        assertNull(XiaozhiBinaryCodec.decode(3, oversizedV3Payload));

        assertThrows(
                IllegalArgumentException.class,
                () -> XiaozhiBinaryCodec.encodeAudio(3, new byte[65536], 0));
    }

    @Test
    void xiaozhiHelloVersionNegotiationAndGoodbyeParsing() {
        XiaozhiProtocol.DeviceEvent.Hello h3 =
                assertInstanceOf(
                        XiaozhiProtocol.DeviceEvent.Hello.class,
                        XiaozhiProtocol.parseDeviceEvent(
                                "{\"type\":\"hello\",\"version\":3,\"transport\":\"websocket\"}"));
        assertEquals(3, h3.version());

        XiaozhiProtocol.DeviceEvent.Goodbye bye =
                assertInstanceOf(
                        XiaozhiProtocol.DeviceEvent.Goodbye.class,
                        XiaozhiProtocol.parseDeviceEvent(
                                "{\"type\":\"goodbye\",\"session_id\":\"s1\"}"));
        assertEquals("s1", bye.sessionId());

        Map<String, Object> helloV1 =
                Json.parseObject(XiaozhiProtocol.serverHello("s1", 24000, 60, 1));
        assertFalse(helloV1.containsKey("version"));
        assertEquals("websocket", helloV1.get("transport"));
        Map<String, Object> helloV3 =
                Json.parseObject(XiaozhiProtocol.serverHello("s1", 24000, 60, 3));
        assertEquals(3, ((Number) helloV3.get("version")).intValue());
    }

    @Test
    void udpCodecNistAes128CtrVectorAndPacketLayout() {
        // NIST SP 800-38A F.5.1 CTR-AES128 已知测试向量（openssl 复核）
        byte[] key = XiaozhiUdpCodec.fromHex("2b7e151628aed2a6abf7158809cf4f3c");
        byte[] iv = XiaozhiUdpCodec.fromHex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff");
        byte[] plain =
                XiaozhiUdpCodec.fromHex(
                        "6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51");
        byte[] expectedCipher =
                XiaozhiUdpCodec.fromHex(
                        "874d6191b620e3261bef6864990db6ce9806f66b7970fdff8617187bb9fffdff");

        // 直接用 JDK Cipher 用我们的参数约定（AES/CTR/NoPadding + 16 字节头 IV）验证向量一致
        try {
            Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            assertArrayEquals(expectedCipher, c.doFinal(plain));
        } catch (Exception e) {
            fail("NIST CTR 向量验证失败", e);
        }

        int ssrc = 0x11223344;
        byte[] nonce = XiaozhiUdpCodec.newNonce(ssrc);
        assertEquals(16, nonce.length);
        assertEquals(0x01, nonce[0] & 0xFF);
        assertEquals(0x11, nonce[4] & 0xFF);
        assertEquals(0x44, nonce[7] & 0xFF);

        byte[] payload = "hello-opus".getBytes(StandardCharsets.UTF_8);
        byte[] pkt = XiaozhiUdpCodec.encryptPacket(key, payload, ssrc, 600, 7);
        assertEquals(16 + payload.length, pkt.length);
        XiaozhiUdpCodec.Header h = XiaozhiUdpCodec.parseHeader(pkt, pkt.length);
        assertNotNull(h);
        assertEquals(ssrc, h.ssrc());
        assertEquals(600, h.timestamp());
        assertEquals(7, h.sequence());
        assertArrayEquals(payload, XiaozhiUdpCodec.decrypt(key, pkt, pkt.length));

        assertNull(XiaozhiUdpCodec.parseHeader(new byte[15], 15));
        byte[] wrongLen = pkt.clone();
        wrongLen[2] = 0x7F;
        assertNull(XiaozhiUdpCodec.parseHeader(wrongLen, wrongLen.length));
        byte[] probePkt = pkt.clone();
        probePkt[0] = 0x02;
        assertNull(XiaozhiUdpCodec.parseHeader(probePkt, probePkt.length));
        assertEquals(32, XiaozhiUdpCodec.toHex(key).length());
    }

    @Test
    void realtimeNewClientEventsAndTurnDetectionShapes() {
        RealtimeServerProtocol.ClientEvent gaManual =
                RealtimeServerProtocol.parseClientEvent(
                        "{\"type\":\"session.update\",\"session\":{\"audio\":{\"input\":{\"turn_detection\":null}}}}");
        RealtimeServerProtocol.ClientEvent.SessionUpdate su =
                assertInstanceOf(RealtimeServerProtocol.ClientEvent.SessionUpdate.class, gaManual);
        assertTrue(su.hasTurnDetection());
        assertNull(su.turnDetection());

        RealtimeServerProtocol.ClientEvent betaVad =
                RealtimeServerProtocol.parseClientEvent(
                        "{\"type\":\"session.update\",\"session\":{\"turn_detection\":{\"type\":\"server_vad\"}}}");
        RealtimeServerProtocol.ClientEvent.SessionUpdate su2 =
                assertInstanceOf(RealtimeServerProtocol.ClientEvent.SessionUpdate.class, betaVad);
        assertTrue(su2.hasTurnDetection());
        assertEquals("server_vad", Json.asObject(su2.turnDetection()).get("type"));

        RealtimeServerProtocol.ClientEvent noTd =
                RealtimeServerProtocol.parseClientEvent(
                        "{\"type\":\"session.update\",\"session\":{\"instructions\":\"hi\"}}");
        assertFalse(((RealtimeServerProtocol.ClientEvent.SessionUpdate) noTd).hasTurnDetection());

        RealtimeServerProtocol.ClientEvent.SessionUpdate withTools =
                assertInstanceOf(
                        RealtimeServerProtocol.ClientEvent.SessionUpdate.class,
                        RealtimeServerProtocol.parseClientEvent(
                                "{\"type\":\"session.update\",\"session\":{\"tools\":[{\"type\":\"function\",\"name\":\"f1\",\"description\":null,\"parameters\":{\"type\":\"object\"}}],\"tool_choice\":\"auto\"}}"));
        assertTrue(withTools.hasTools());
        assertEquals(1, withTools.tools().size());
        assertTrue(withTools.hasToolChoice());

        assertInstanceOf(
                RealtimeServerProtocol.ClientEvent.InputAudioCommit.class,
                RealtimeServerProtocol.parseClientEvent(
                        "{\"type\":\"input_audio_buffer.commit\"}"));
        assertInstanceOf(
                RealtimeServerProtocol.ClientEvent.InputAudioClear.class,
                RealtimeServerProtocol.parseClientEvent("{\"type\":\"input_audio_buffer.clear\"}"));

        RealtimeServerProtocol.ClientEvent.ResponseCreate rc =
                assertInstanceOf(
                        RealtimeServerProtocol.ClientEvent.ResponseCreate.class,
                        RealtimeServerProtocol.parseClientEvent(
                                "{\"type\":\"response.create\",\"response\":{\"instructions\":\"简短点\"}}"));
        assertEquals("简短点", rc.responseOverrides().get("instructions"));

        RealtimeServerProtocol.ClientEvent.ConversationItemCreate ci =
                assertInstanceOf(
                        RealtimeServerProtocol.ClientEvent.ConversationItemCreate.class,
                        RealtimeServerProtocol.parseClientEvent(
                                "{\"type\":\"conversation.item.create\",\"item\":{\"type\":\"function_call_output\",\"call_id\":\"c1\",\"output\":\"ok\"}}"));
        assertEquals("function_call_output", ci.item().get("type"));
    }

    @Test
    void realtimeOutboundBuildersCarryOfficialFieldNames() {
        Map<String, Object> committed =
                Json.parseObject(
                        RealtimeServerProtocol.inputAudioBufferCommitted("item_1", "item_0"));
        assertEquals("input_audio_buffer.committed", committed.get("type"));
        assertEquals("item_1", committed.get("item_id"));
        assertEquals("item_0", committed.get("previous_item_id"));
        assertNotNull(committed.get("event_id"));

        Map<String, Object> fcDone =
                Json.parseObject(
                        RealtimeServerProtocol.responseFunctionCallArgumentsDone(
                                "r1", "it1", 0, "call1", "f", "{}"));
        assertEquals("response.function_call_arguments.done", fcDone.get("type"));
        assertEquals("r1", fcDone.get("response_id"));
        assertEquals("it1", fcDone.get("item_id"));
        assertEquals(0, ((Number) fcDone.get("output_index")).intValue());
        assertEquals("call1", fcDone.get("call_id"));
        assertEquals("f", fcDone.get("name"));
        assertEquals("{}", fcDone.get("arguments"));

        Map<String, Object> convDone =
                Json.parseObject(
                        RealtimeServerProtocol.conversationItemDone(Map.of("id", "i1"), null));
        assertEquals("conversation.item.done", convDone.get("type"));
        assertEquals("i1", Json.asObject(convDone.get("item")).get("id"));

        // 旧签名 JSON 形状完全不变（无多余 output 字段）
        Map<String, Object> oldDone =
                Json.parseObject(RealtimeServerProtocol.responseDone("r1", "cancelled"));
        Map<String, Object> oldResp = Json.asObject(oldDone.get("response"));
        assertFalse(oldResp.containsKey("output"));
        assertEquals("cancelled", oldResp.get("status"));
        assertEquals(
                "server_error",
                Json.asObject(Json.parseObject(RealtimeServerProtocol.error("c", "m")).get("error"))
                        .get("type"));
    }
}
