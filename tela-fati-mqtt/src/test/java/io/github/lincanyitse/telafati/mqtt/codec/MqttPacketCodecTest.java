package io.github.lincanyitse.telafati.mqtt.codec;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class MqttPacketCodecTest {

    private static final HexFormat HEX = HexFormat.of();

    private static byte[] hex(String s) {
        return HEX.parseHex(s);
    }

    @Test
    void exactWireByteVectors() {
        assertArrayEquals(
                hex("20020000"), MqttPacketCodec.encode(new MqttPacket.ConnAck(false, 0)));
        assertArrayEquals(hex("20020104"), MqttPacketCodec.encode(new MqttPacket.ConnAck(true, 4)));
        assertArrayEquals(hex("c000"), MqttPacketCodec.encode(new MqttPacket.PingReq()));
        assertArrayEquals(hex("d000"), MqttPacketCodec.encode(new MqttPacket.PingResp()));
        assertArrayEquals(hex("e000"), MqttPacketCodec.encode(new MqttPacket.Disconnect()));
        assertArrayEquals(hex("b002000a"), MqttPacketCodec.encode(new MqttPacket.UnsubAck(10)));
        assertArrayEquals(hex("62021234"), MqttPacketCodec.encode(MqttPacket.Ack.pubRel(0x1234)));
        assertArrayEquals(hex("40020001"), MqttPacketCodec.encode(MqttPacket.Ack.pubAck(1)));
        assertArrayEquals(
                hex("820800050003612f6201"),
                MqttPacketCodec.encode(
                        new MqttPacket.Subscribe(
                                5, List.of(new MqttPacket.TopicFilter("a/b", 1)))));
        assertArrayEquals(
                hex("320700017400076869"),
                MqttPacketCodec.encode(
                        new MqttPacket.Publish(
                                "t", "hi".getBytes(StandardCharsets.UTF_8), 1, 7, false, false)));

        byte[] subAck = MqttPacketCodec.encode(new MqttPacket.SubAck(5, List.of(0, 2, 0x80)));
        assertArrayEquals(hex("90050005000280"), subAck);
    }

    @Test
    void connectExactVectorAndRoundTrip() throws Exception {
        MqttPacket.Connect c =
                new MqttPacket.Connect(
                        "cid",
                        "user",
                        "pw".getBytes(StandardCharsets.UTF_8),
                        true,
                        60,
                        new MqttPacket.Will(
                                "will/t", "bye".getBytes(StandardCharsets.UTF_8), 1, true));
        byte[] encoded = MqttPacketCodec.encode(c);
        MqttPacket decoded = decodeOne(encoded);
        assertEquals(c, decoded);
        assertEquals(
                "pw",
                new String(((MqttPacket.Connect) decoded).password(), StandardCharsets.UTF_8));

        // 无 username 无 will 的最小 CONNECT 精确字节：body=10+5=15(0x0F)
        MqttPacket minimal = new MqttPacket.Connect("cid", null, null, true, 60, null);
        assertArrayEquals(
                hex("100f00044d5154540402003c0003636964"), MqttPacketCodec.encode(minimal));
        assertFalse(c.toString().contains("pw=\""));
        assertTrue(c.toString().contains("<redacted>"));
        String pwHex = HexFormat.of().formatHex("SuperSecretPw!".getBytes(StandardCharsets.UTF_8));
        MqttPacket secretC =
                new MqttPacket.Connect(
                        "x",
                        "u",
                        "SuperSecretPw!".getBytes(StandardCharsets.UTF_8),
                        true,
                        10,
                        null);
        assertFalse(secretC.toString().contains("SuperSecretPw!"));
        assertFalse(secretC.toString().contains(pwHex));
    }

    @Test
    void remainingLengthBoundariesAndOverflow() throws Exception {
        int[] bodyTargets = {127, 128, 16383, 16384, 2097151, 2097152};
        String[] prefixes = {"307f", "308001", "30ff7f", "30808001", "30ffff7f", "3080808001"};
        for (int i = 0; i < bodyTargets.length; i++) {
            int payloadLen = bodyTargets[i] - 3;
            byte[] payload = new byte[payloadLen];
            MqttPacket.Publish p = new MqttPacket.Publish("a", payload, 0, 0, false, false);
            byte[] enc = MqttPacketCodec.encode(p);
            byte[] expectedHeader = hex(prefixes[i]);
            assertEquals(bodyTargets[i] + expectedHeader.length, enc.length);
            assertArrayEquals(expectedHeader, Arrays.copyOf(enc, expectedHeader.length));
            MqttPacket decoded =
                    MqttPacketCodec.decode(new ByteArrayInputStream(enc), bodyTargets[i] + 100);
            assertArrayEquals(payload, ((MqttPacket.Publish) decoded).payload());
        }

        assertThrows(
                MqttProtocolException.class,
                () -> MqttPacketCodec.decode(new ByteArrayInputStream(hex("30ffffff7f")), 1024));
        assertThrows(
                MqttProtocolException.class,
                () -> MqttPacketCodec.decode(new ByteArrayInputStream(hex("3080808001")), 1024));
    }

    @Test
    void rejectsMalformedPacketsAndPartialEof() throws Exception {
        // QoS 位为 3
        assertThrows(MqttProtocolException.class, () -> decodeOne(hex("360300016100")));
        // QoS 0 DUP=1
        assertThrows(MqttProtocolException.class, () -> decodeOne(hex("380300016100")));
        // SUBSCRIBE flags 非 0x02
        assertThrows(MqttProtocolException.class, () -> decodeOne(hex("800600010003612f6200")));
        // PUBACK packetId=0
        assertThrows(MqttProtocolException.class, () -> decodeOne(hex("40020000")));
        // PUBLISH topic 含通配符
        assertThrows(MqttProtocolException.class, () -> decodeOne(hex("300300012b")));
        // topic 含 NUL（U+0000）
        assertThrows(MqttProtocolException.class, () -> decodeOne(hex("300400026100")));
        // 非法 UTF-8（overlong 编码）
        assertThrows(MqttProtocolException.class, () -> decodeOne(hex("30040002c0af")));
        // PINGREQ 带多余字节
        assertThrows(MqttProtocolException.class, () -> decodeOne(hex("c00100")));
        // UNSUBACK 带多余 reason code（MQTT 5 形状不应在 3.1.1 接受）
        assertThrows(MqttProtocolException.class, () -> decodeOne(hex("b003000100")));
        // passwordFlag=1 而 usernameFlag=0
        assertThrows(
                MqttProtocolException.class, () -> decodeOne(hex("100c00044d5154540442003c0000")));
        // maxPacketSize 超限
        assertThrows(
                MqttProtocolException.class,
                () -> MqttPacketCodec.decode(new ByteArrayInputStream(hex("303230")), 10));

        // 读到一半 EOF
        assertThrows(
                IOException.class,
                () -> MqttPacketCodec.decode(new ByteArrayInputStream(hex("32050001")), 1024));
        assertNull(MqttPacketCodec.decode(new ByteArrayInputStream(new byte[0]), 1024));
    }

    @Test
    void unsupportedMqtt5ConnectRejectedBeforePayloadParsing() {
        // 协议名 MQTT level 5，flags 0x02，keepalive 60，clientId 空，后接 MQTT 5 Properties 长度字节 0（本不应被解析）
        byte[] v5 = hex("100d00044d5154540502003c000000");
        UnsupportedMqttVersionException ex =
                assertThrows(UnsupportedMqttVersionException.class, () -> decodeOne(v5));
        assertEquals(5, ex.protocolLevel());
    }

    @Test
    void fragmentedByteByByteStreamAndMultipleFrames() throws Exception {
        byte[] p1 = MqttPacketCodec.encode(MqttPacket.Ack.pubAck(9));
        byte[] p2 =
                MqttPacketCodec.encode(
                        new MqttPacket.Publish("x/y", new byte[] {1, 2, 3}, 1, 10, false, true));
        byte[] p3 = MqttPacketCodec.encode(new MqttPacket.PingReq());
        byte[] all = new byte[p1.length + p2.length + p3.length];
        System.arraycopy(p1, 0, all, 0, p1.length);
        System.arraycopy(p2, 0, all, p1.length, p2.length);
        System.arraycopy(p3, 0, all, p1.length + p2.length, p3.length);

        InputStream slow =
                new InputStream() {
                    private int pos;

                    @Override
                    public int read() {
                        return pos < all.length ? all[pos++] & 0xFF : -1;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) {
                        if (pos >= all.length) return -1;
                        b[off] = all[pos++];
                        return 1;
                    }
                };

        assertEquals(MqttPacket.Ack.pubAck(9), MqttPacketCodec.decode(slow, 1024));
        assertInstanceOf(MqttPacket.Publish.class, MqttPacketCodec.decode(slow, 1024));
        assertInstanceOf(MqttPacket.PingReq.class, MqttPacketCodec.decode(slow, 1024));
        assertNull(MqttPacketCodec.decode(slow, 1024));
    }

    private static MqttPacket decodeOne(byte[] bytes) throws IOException {
        return MqttPacketCodec.decode(new ByteArrayInputStream(bytes), 1024 * 1024);
    }
}
