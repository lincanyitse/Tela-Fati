package io.github.lincanyitse.telafati.mqtt.broker;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacketCodec;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class MqttBrokerIntegrationTest {

    private static final int MAX = 1_048_576;
    private final List<MqttServer> servers = new ArrayList<>();
    private final List<RawClient> clients = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (RawClient c : clients) c.closeQuietly();
        for (MqttServer s : servers) s.close();
    }

    @Test
    void subscriptionRoutingQosDowngradeIndependentPacketIdsAndOrder() throws Exception {
        MqttServer server = startServer(MqttBrokerConfig.defaults(), null);

        RawClient sub1 = newClient(server);
        assertEquals(0, sub1.connect("sub1", null, null, true, 60, null).returnCode());
        sub1.send(
                new MqttPacket.Subscribe(
                        21,
                        List.of(
                                new MqttPacket.TopicFilter("devices/+/temp", 0),
                                new MqttPacket.TopicFilter("alerts", 2),
                                new MqttPacket.TopicFilter("other", 1))));
        MqttPacket.SubAck ack1 = assertInstanceOf(MqttPacket.SubAck.class, sub1.next());
        assertEquals(List.of(0, 2, 1), ack1.returnCodes());

        RawClient sub2 = newClient(server);
        assertEquals(0, sub2.connect("sub2", null, null, true, 60, null).returnCode());
        sub2.send(new MqttPacket.Subscribe(1, List.of(new MqttPacket.TopicFilter("devices/#", 2))));
        assertInstanceOf(MqttPacket.SubAck.class, sub2.next());

        RawClient pub = newClient(server);
        assertEquals(0, pub.connect("pub", null, null, true, 60, null).returnCode());

        // 发布 QoS1 packetId=99 到 devices/a/temp；重叠 filter 的 sub1 只收到一次且 QoS 降级为 min(1,0)=0（另 alerts
        // 单独测）
        pub.send(
                new MqttPacket.Publish(
                        "devices/a/temp",
                        "22".getBytes(StandardCharsets.UTF_8),
                        1,
                        99,
                        false,
                        false));
        assertEquals(MqttPacket.Ack.pubAck(99), pub.next());

        MqttPacket.Publish gotSub1 = assertInstanceOf(MqttPacket.Publish.class, sub1.next());
        assertEquals(0, gotSub1.qos());
        assertEquals(0, gotSub1.packetId());
        assertFalse(gotSub1.retain());
        assertEquals("22", new String(gotSub1.payload(), StandardCharsets.UTF_8));
        sub1.expectTimeout(200);

        MqttPacket.Publish gotSub2 = assertInstanceOf(MqttPacket.Publish.class, sub2.next());
        // sub2 订阅 qos=2、发布 qos=1 -> 生效 qos=1，且 packetId 为 sub2 本连接的独立 ID（不是 99）
        assertEquals(1, gotSub2.qos());
        assertTrue(gotSub2.packetId() > 0 && gotSub2.packetId() != 99);
        sub2.send(MqttPacket.Ack.pubAck(gotSub2.packetId()));

        // 发布 QoS2 到 alerts（sub1 第一个 filter 命中 qos=2）验证合并最高订阅 QoS 与独立 ID
        pub.send(
                new MqttPacket.Publish(
                        "alerts", "fire".getBytes(StandardCharsets.UTF_8), 2, 100, false, false));
        assertEquals(MqttPacket.Ack.pubRec(100), pub.next());
        sub1.expectTimeout(150);
        pub.send(MqttPacket.Ack.pubRel(100));
        assertEquals(MqttPacket.Ack.pubComp(100), pub.next());

        MqttPacket.Publish gotAlert = assertInstanceOf(MqttPacket.Publish.class, sub1.next());
        assertEquals(2, gotAlert.qos());
        assertEquals("fire", new String(gotAlert.payload(), StandardCharsets.UTF_8));
        sub1.send(MqttPacket.Ack.pubRec(gotAlert.packetId()));
        assertEquals(MqttPacket.Ack.pubRel(gotAlert.packetId()), sub1.next());
        sub1.send(MqttPacket.Ack.pubComp(gotAlert.packetId()));
    }

    @Test
    void subscriptionDuplicateFiltersPreserveOrderAndUnsubAckExactBytes() throws Exception {
        MqttServer server = startServer(MqttBrokerConfig.defaults(), null);
        RawClient c = newClient(server);
        c.connect("order-sub", null, null, true, 60, null);
        c.send(
                new MqttPacket.Subscribe(
                        7,
                        List.of(
                                new MqttPacket.TopicFilter("b", 0),
                                new MqttPacket.TopicFilter("a", 2),
                                new MqttPacket.TopicFilter("b", 1),
                                new MqttPacket.TopicFilter("bad/#/filter", 1))));
        MqttPacket.SubAck ack = assertInstanceOf(MqttPacket.SubAck.class, c.next());
        assertEquals(4, ack.returnCodes().size());
        assertEquals(List.of(0, 2, 1, 0x80), ack.returnCodes());

        c.send(new MqttPacket.Unsubscribe(8, List.of("never-subscribed", "b")));
        // 手动从 socket 读取原始字节验证 UNSUBACK 严格 4 字节且无多余 MQTT5 reason code
        byte[] rawUnsubAck = readRawExact(c, 4);
        assertArrayEquals(new byte[] {(byte) 0xB0, 0x02, 0x00, 0x08}, rawUnsubAck);
    }

    @Test
    void unsubscribeStopsDeliveryAndPingPongWorks() throws Exception {
        MqttServer server = startServer(MqttBrokerConfig.defaults(), null);
        RawClient sub = newClient(server);
        sub.connect("u-sub", null, null, true, 0, null);
        sub.send(
                new MqttPacket.Subscribe(
                        1,
                        List.of(
                                new MqttPacket.TopicFilter("keep", 0),
                                new MqttPacket.TopicFilter("drop", 0))));
        sub.next();

        RawClient pub = newClient(server);
        pub.connect("u-pub", null, null, true, 0, null);
        // 取消 sub 对 drop 的订阅后再验证投递停止
        sub.send(new MqttPacket.Unsubscribe(3, List.of("drop")));
        assertEquals(new MqttPacket.UnsubAck(3), sub.next());

        pub.send(new MqttPacket.Publish("drop", new byte[] {1}, 0, 0, false, false));
        pub.send(new MqttPacket.Publish("keep", new byte[] {2}, 0, 0, false, false));
        MqttPacket.Publish got = assertInstanceOf(MqttPacket.Publish.class, sub.next());
        assertEquals("keep", got.topic());
        sub.expectTimeout(150);

        sub.send(new MqttPacket.PingReq());
        assertEquals(new MqttPacket.PingResp(), sub.next());
    }

    @Test
    void duplicateClientIdTakeoverDoesNotRemoveNewSessionOnOldClose() throws Exception {
        MqttServer server = startServer(MqttBrokerConfig.defaults(), null);
        RawClient oldC = newClient(server);
        oldC.connect("same-id", null, null, true, 60, null);
        oldC.send(new MqttPacket.Subscribe(1, List.of(new MqttPacket.TopicFilter("old/topic", 0))));
        oldC.next();

        RawClient newC = newClient(server);
        newC.connect("same-id", null, null, true, 60, null);
        newC.send(new MqttPacket.Subscribe(1, List.of(new MqttPacket.TopicFilter("new/topic", 0))));
        assertInstanceOf(MqttPacket.SubAck.class, newC.next());

        // 等旧 socket 断开清理完成
        Thread.sleep(200);
        assertEquals(1, server.sessionCount());
        oldC.socket.setSoTimeout(500);
        try {
            int b = oldC.buffered.read();
            assertEquals(-1, b, "被接管旧连接应收到 EOF");
        } catch (SocketException closedExpected) {
            // 连接已关闭抛 SocketException 同样符合预期
        }

        RawClient pub = newClient(server);
        pub.connect("p", null, null, true, 60, null);
        pub.send(new MqttPacket.Publish("new/topic", new byte[] {9}, 0, 0, false, false));
        pub.send(new MqttPacket.Publish("old/topic", new byte[] {8}, 0, 0, false, false));
        MqttPacket.Publish got = assertInstanceOf(MqttPacket.Publish.class, newC.next());
        assertEquals("new/topic", got.topic());
        newC.expectTimeout(150);
    }

    @Test
    void keepAliveTimeoutClosesIdleClient() throws Exception {
        MqttServer server = startServer(MqttBrokerConfig.defaults(), null);
        RawClient c = newClient(server);
        c.connect("ka1", null, null, true, 1, null);
        long start = System.currentTimeMillis();
        // 客户端静默，服务端应在 1.5 秒左右主动关闭连接
        c.socket.setSoTimeout(4_000);
        try {
            MqttPacket p = c.next();
            assertTrue(p == null, "KeepAlive 超时后不应再收到业务报文: " + p);
        } catch (IOException closedExpected) {
            // 超时关闭触发 IOException 亦符合预期
        }
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(elapsed < 3_800, "KeepAlive 超时关闭耗时异常: " + elapsed + "ms");
    }

    @Test
    void willPublishedOnAbruptCloseButNotOnDisconnect() throws Exception {
        MqttServer server = startServer(MqttBrokerConfig.defaults(), null);
        RawClient sub = newClient(server);
        sub.connect("will-sub", null, null, true, 0, null);
        sub.send(new MqttPacket.Subscribe(1, List.of(new MqttPacket.TopicFilter("lwt/#", 0))));
        sub.next();

        MqttPacket.Will will =
                new MqttPacket.Will("lwt/a", "dead".getBytes(StandardCharsets.UTF_8), 0, false);
        RawClient w1 = newClient(server);
        w1.connect("w1", null, null, true, 0, will);
        w1.closeQuietly(); // 异常断开
        MqttPacket.Publish got = assertInstanceOf(MqttPacket.Publish.class, sub.next());
        assertEquals("lwt/a", got.topic());

        RawClient w2 = newClient(server);
        w2.connect("w2", null, null, true, 0, will);
        w2.send(new MqttPacket.Disconnect());
        w2.closeQuietly();
        sub.expectTimeout(250);
    }

    @Test
    void connectValidationAuthAndServerCloseIdempotent() throws Exception {
        MqttBrokerConfig cfg =
                MqttBrokerConfig.defaults()
                        .withPort(0)
                        .withAuthenticator(ctx -> {
                            byte[] pw = ctx.password();
                            if (pw != null
                                    && "letmein".equals(new String(pw, StandardCharsets.UTF_8))) {
                                return MqttAuthResult.allow();
                            }
                            return MqttAuthResult.reject(4, "bad credentials");
                        });
        MqttServer server = startServer(cfg, null);

        // 首包非 CONNECT 直接断开
        RawClient badFirst = newClient(server);
        badFirst.send(new MqttPacket.PingReq());
        assertThrows(
                IOException.class,
                () -> {
                    int b = badFirst.rawIn.read();
                    if (b < 0) throw new EOFException("closed");
                });

        // 密码错误回 CONNACK returnCode=4 字节精确且关闭
        RawClient wrongPw = newClient(server);
        wrongPw.send(
                new MqttPacket.Connect(
                        "auth1", "u", "wrong".getBytes(StandardCharsets.UTF_8), true, 30, null));
        byte[] rawConnAck = readRawExact(wrongPw, 4);
        assertArrayEquals(new byte[] {0x20, 0x02, 0x00, 0x04}, rawConnAck);

        // 正确密码通过
        RawClient ok = newClient(server);
        MqttPacket.ConnAck okAck =
                ok.connect(
                        "auth2", "u", "letmein".getBytes(StandardCharsets.UTF_8), true, 30, null);
        assertEquals(0, okAck.returnCode());

        // 非法 protocol level=3 收到 CONNACK code 1
        MqttServer defaultAuthServer = startServer(MqttBrokerConfig.defaults(), null);
        RawClient lvl3 = new RawClient(defaultAuthServer.port());
        clients.add(lvl3);
        lvl3.sendRaw(hexBytes("100c00044d5154540302003c0003616263"));
        assertArrayEquals(new byte[] {0x20, 0x02, 0x00, 0x01}, readRawExact(lvl3, 4));

        // cleanSession=false 空 clientId 拒绝 code=2
        RawClient emptyId = new RawClient(defaultAuthServer.port());
        clients.add(emptyId);
        assertEquals(2, emptyId.connect("", null, null, false, 10, null).returnCode());

        server.close();
        server.close();
        assertFalse(server.isRunning());
    }

    private MqttServer startServer(MqttBrokerConfig config, MqttServerListener listener) {
        MqttServer s = new MqttServer(config.withPort(0));
        if (listener != null) s.addListener(listener);
        s.start();
        servers.add(s);
        return s;
    }

    private RawClient newClient(MqttServer server) throws IOException {
        RawClient c = new RawClient(server.port());
        clients.add(c);
        return c;
    }

    private static byte[] readRawExact(RawClient c, int n) throws IOException {
        return c.readRaw(n);
    }

    private static byte[] hexBytes(String s) {
        return HexFormat.of().parseHex(s);
    }

    private static final class RawClient {
        final Socket socket;
        final InputStream rawIn;
        final OutputStream out;
        final BufferedInputStream buffered;
        private boolean rawConsumed;

        RawClient(int port) throws IOException {
            socket = new Socket("127.0.0.1", port);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(4_000);
            rawIn = socket.getInputStream();
            buffered = new BufferedInputStream(rawIn, 8192);
            out = socket.getOutputStream();
        }

        void send(MqttPacket packet) throws IOException {
            out.write(MqttPacketCodec.encode(packet));
            out.flush();
        }

        void sendRaw(byte[] bytes) throws IOException {
            out.write(bytes);
            out.flush();
        }

        MqttPacket.ConnAck connect(
                String clientId,
                String username,
                byte[] password,
                boolean clean,
                int keepAlive,
                MqttPacket.Will will)
                throws IOException {
            send(new MqttPacket.Connect(clientId, username, password, clean, keepAlive, will));
            MqttPacket pkt = MqttPacketCodec.decode(buffered, MAX);
            return assertInstanceOf(MqttPacket.ConnAck.class, pkt);
        }

        MqttPacket next() throws IOException {
            assertFalse(rawConsumed, "已读取原始字节，请统一使用一种读取方式");
            return MqttPacketCodec.decode(buffered, MAX);
        }

        byte[] readRaw(int n) throws IOException {
            rawConsumed = true;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            int remain = n;
            while (remain > 0) {
                int r = buffered.read();
                if (r < 0) throw new EOFException("raw eof");
                bos.write(r);
                remain--;
            }
            return bos.toByteArray();
        }

        void expectTimeout(int ms) throws IOException {
            assertFalse(rawConsumed);
            int prev = socket.getSoTimeout();
            socket.setSoTimeout(ms);
            try {
                MqttPacket p = MqttPacketCodec.decode(buffered, MAX);
                throw new AssertionError("期望超时却收到报文: " + p);
            } catch (SocketTimeoutException expected) {
                // 预期超时即通过
            } finally {
                socket.setSoTimeout(prev);
            }
        }

        void closeQuietly() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 测试清理忽略
            }
        }
    }
}
