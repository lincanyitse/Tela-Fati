package io.github.lincanyitse.telafati.mqtt.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.lincanyitse.telafati.mqtt.broker.MqttAuthResult;
import io.github.lincanyitse.telafati.mqtt.broker.MqttBrokerConfig;
import io.github.lincanyitse.telafati.mqtt.broker.MqttServer;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacketCodec;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MqttClientTest {

    @Test
    void clientWireBytesAgainstScriptedRawServer() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            Thread serverThread =
                    Thread.ofVirtual()
                            .start(() -> {
                                try (Socket s = listener.accept()) {
                                    s.setTcpNoDelay(true);
                                    BufferedInputStream in =
                                            new BufferedInputStream(s.getInputStream());
                                    // 1. 读取并验证 CONNECT
                                    MqttPacket.Connect conn =
                                            assertInstanceOf(
                                                    MqttPacket.Connect.class,
                                                    MqttPacketCodec.decode(in, 1_048_576));
                                    assertEquals("script-cid", conn.clientId());
                                    assertEquals("alice", conn.username());
                                    assertArrayEquals(
                                            "secret-pw".getBytes(StandardCharsets.UTF_8),
                                            conn.password());

                                    // 回手写固定字节 CONNACK
                                    writeRaw(s, new byte[] {0x20, 0x02, 0x00, 0x00});

                                    // 2. 读取 SUBSCRIBE，检查 flags 与可变 packetId，回手写 SUBACK
                                    MqttPacket.Subscribe sub =
                                            assertInstanceOf(
                                                    MqttPacket.Subscribe.class,
                                                    MqttPacketCodec.decode(in, 1_048_576));
                                    assertTrue(sub.packetId() > 0);
                                    int pid = sub.packetId();
                                    writeRaw(
                                            s,
                                            new byte[] {
                                                (byte) 0x90,
                                                0x03,
                                                (byte) (pid >>> 8),
                                                (byte) pid,
                                                0x01
                                            });

                                    // 3. 读取 QoS1 PUBLISH，回手写 PUBACK
                                    MqttPacket.Publish pub =
                                            assertInstanceOf(
                                                    MqttPacket.Publish.class,
                                                    MqttPacketCodec.decode(in, 1_048_576));
                                    assertEquals(1, pub.qos());
                                    writeRaw(
                                            s,
                                            new byte[] {
                                                0x40,
                                                0x02,
                                                (byte) (pub.packetId() >>> 8),
                                                (byte) pub.packetId()
                                            });

                                    // 4. 手写推送一条 QoS0 PUBLISH（topic "srv/push"，payload
                                    // "hi"：body=2+8+2=12 字节）
                                    writeRaw(
                                            s,
                                            new byte[] {
                                                0x30, 0x0C, 0x00, 0x08, 's', 'r', 'v', '/', 'p',
                                                'u', 's', 'h', 'h', 'i'
                                            });

                                    // 5. 期待客户端主动发送 DISCONNECT（精确字节 E0 00）
                                    int b1 = in.read();
                                    int b2 = in.read();
                                    assertEquals(0xE0, b1 & 0xFF);
                                    assertEquals(0x00, b2 & 0xFF);
                                } catch (Exception e) {
                                    throw new RuntimeException(e);
                                }
                            });

            MqttClientOptions opts =
                    MqttClientOptions.of("127.0.0.1", listener.getLocalPort(), "script-cid")
                            .withUsername("alice")
                            .withPassword("secret-pw")
                            .withKeepAliveSeconds(30);
            assertFalse(opts.toString().contains("secret-pw"));

            try (MqttClient client = new MqttClient(opts)) {
                LinkedBlockingQueue<String> inbox = new LinkedBlockingQueue<>();
                client.setMessageListener((topic, payload) ->
                        inbox.offer(topic + "=" + new String(payload, StandardCharsets.UTF_8)));
                client.connect();
                assertTrue(client.isConnected());
                assertEquals(1, client.subscribe("srv/push", 1));
                client.publish("cmd/go", new byte[] {7}, 1, false);

                String pushed = inbox.poll(3, TimeUnit.SECONDS);
                assertEquals("srv/push=hi", pushed);

                client.disconnect();
                assertFalse(client.isConnected());
                // 手动 disconnect 后即使开启 autoReconnect 也不应重连
                client.close();
                client.close();
                assertFalse(client.isConnected());
            }
            serverThread.join(3_000);
            assertFalse(serverThread.isAlive(), "脚本服务端线程未正常完成");
        }
    }

    @Test
    void clientAgainstEmbeddedBrokerRoundTrip() throws Exception {
        MqttBrokerConfig cfg = MqttBrokerConfig.defaults().withPort(0);
        try (MqttServer broker = new MqttServer(cfg)) {
            broker.start();
            MqttClientOptions subOpts =
                    MqttClientOptions.of("127.0.0.1", broker.port(), "c-sub")
                            .withConnectTimeout(4000);
            MqttClientOptions pubOpts =
                    MqttClientOptions.of("127.0.0.1", broker.port(), "c-pub")
                            .withConnectTimeout(4000);
            try (MqttClient sub = new MqttClient(subOpts);
                    MqttClient pub = new MqttClient(pubOpts)) {
                LinkedBlockingQueue<MqttPacket.Publish> received = new LinkedBlockingQueue<>();
                sub.setMessageListener(
                        (t, b) -> received.offer(new MqttPacket.Publish(t, b, 0, 0, false, false)));
                sub.connect();
                pub.connect();

                assertEquals(0, sub.subscribe("chat/+", 0));
                assertEquals(1, sub.subscribe("qos1/topic", 1));

                pub.publish("chat/hello", "h1".getBytes(StandardCharsets.UTF_8), 0, false);
                MqttPacket.Publish m1 = received.poll(3, TimeUnit.SECONDS);
                assertNotNull(m1);
                assertEquals("chat/hello", m1.topic());
                assertArrayEquals("h1".getBytes(StandardCharsets.UTF_8), m1.payload());

                pub.publish("qos1/topic", "q1".getBytes(StandardCharsets.UTF_8), 1, false);
                MqttPacket.Publish m2 = received.poll(3, TimeUnit.SECONDS);
                assertNotNull(m2);
                assertEquals("qos1/topic", m2.topic());

                pub.publish("chat/qos2", "q2".getBytes(StandardCharsets.UTF_8), 2, false);
                MqttPacket.Publish m3 = received.poll(3, TimeUnit.SECONDS);
                assertNotNull(m3);
                assertEquals("chat/qos2", m3.topic());

                sub.unsubscribe("chat/+");
                pub.publish("chat/after", "no".getBytes(StandardCharsets.UTF_8), 0, false);
                assertEquals(null, received.poll(200, TimeUnit.MILLISECONDS));

                // 批量订阅多主题且并发 packetId 不串包
                List<Integer> codes =
                        sub.subscribe(
                                List.of(
                                        new MqttPacket.TopicFilter("multi/a", 0),
                                        new MqttPacket.TopicFilter("multi/b", 1)));
                assertEquals(List.of(0, 1), codes);
            }
            long deadline = System.currentTimeMillis() + 2_000;
            while (broker.sessionCount() != 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(0, broker.sessionCount());
        }
    }

    @Test
    void rejectedConnectThrowsChineseWithoutPasswordLeak() throws Exception {
        String secret = "SuperSecretPw!987";
        MqttBrokerConfig cfg =
                MqttBrokerConfig.defaults()
                        .withPort(0)
                        .withAuthenticator(ctx -> MqttAuthResult.reject(5, "denied"));
        try (MqttServer broker = new MqttServer(cfg)) {
            broker.start();
            MqttClientOptions opts =
                    MqttClientOptions.of("127.0.0.1", broker.port(), "rejected-c")
                            .withUsername("u")
                            .withPassword(secret)
                            .withConnectTimeout(3000);
            try (MqttClient client = new MqttClient(opts)) {
                IllegalStateException ex =
                        assertThrows(IllegalStateException.class, client::connect);
                assertTrue(ex.getMessage().contains("拒绝"));
                assertFalse(ex.getMessage().contains(secret));
            }
        }
    }

    @Test
    void sessionPresentReflectsConnAckAndCleanSessionNormalizes() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            AtomicReference<Throwable> serverError = new AtomicReference<>();
            Thread serverThread =
                    Thread.ofVirtual()
                            .start(() -> {
                                try {
                                    // 第一次连接：回 sessionPresent=true
                                    try (Socket s = acceptAndReadConnect(listener)) {
                                        writePacket(s, new MqttPacket.ConnAck(true, 0));
                                        Thread.sleep(200);
                                    }
                                    // 第二次连接：回 sessionPresent=false
                                    try (Socket s = acceptAndReadConnect(listener)) {
                                        writePacket(s, new MqttPacket.ConnAck(false, 0));
                                        Thread.sleep(200);
                                    }
                                } catch (Throwable t) {
                                    serverError.set(t);
                                }
                            });
            try (MqttClient persistent =
                            new MqttClient(
                                    MqttClientOptions.of(
                                                    "127.0.0.1", listener.getLocalPort(), "sp-c")
                                            .withCleanSession(false)
                                            .withKeepAliveSeconds(0));
                    MqttClient clean =
                            new MqttClient(
                                    MqttClientOptions.of(
                                                    "127.0.0.1", listener.getLocalPort(), "clean-c")
                                            .withCleanSession(true)
                                            .withKeepAliveSeconds(0))) {
                persistent.connect();
                assertTrue(persistent.sessionPresent(), "cleanSession=false 且 Broker 回 1 应为 true");
                persistent.disconnect();
                clean.connect();
                assertFalse(clean.sessionPresent(), "cleanSession=true 时 sessionPresent 恒为 false");
                clean.disconnect();
            }
            serverThread.join(3_000);
            assertFalse(serverThread.isAlive(), "脚本服务端线程未正常结束");
            if (serverError.get() != null) fail("脚本服务端断言失败", serverError.get());
        }
    }

    @Test
    void persistentClientReconnectResendsInflightWithDupAndSkipsResubscribe() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            AtomicInteger firstPid = new AtomicInteger(-1);
            AtomicBoolean sawSubscribeOnReconnect = new AtomicBoolean(false);
            AtomicReference<Throwable> serverError = new AtomicReference<>();
            Thread serverThread =
                    Thread.ofVirtual()
                            .start(() -> {
                                try {
                                    // 第一次连接：正常握手、订阅、收到 qos1 PUBLISH 不回 PUBACK，直接断开
                                    try (Socket s = listener.accept()) {
                                        s.setTcpNoDelay(true);
                                        BufferedInputStream in =
                                                new BufferedInputStream(s.getInputStream());
                                        MqttPacket.Connect conn =
                                                assertInstanceOf(
                                                        MqttPacket.Connect.class,
                                                        MqttPacketCodec.decode(
                                                                in,
                                                                MqttPacketCodec
                                                                        .DEFAULT_MAX_PACKET_SIZE));
                                        assertFalse(conn.cleanSession());
                                        writePacket(s, new MqttPacket.ConnAck(false, 0));

                                        MqttPacket.Subscribe sub =
                                                assertInstanceOf(
                                                        MqttPacket.Subscribe.class,
                                                        MqttPacketCodec.decode(
                                                                in,
                                                                MqttPacketCodec
                                                                        .DEFAULT_MAX_PACKET_SIZE));
                                        int spid = sub.packetId();
                                        writePacket(s, new MqttPacket.SubAck(spid, List.of(1)));

                                        MqttPacket.Publish pub =
                                                assertInstanceOf(
                                                        MqttPacket.Publish.class,
                                                        MqttPacketCodec.decode(
                                                                in,
                                                                MqttPacketCodec
                                                                        .DEFAULT_MAX_PACKET_SIZE));
                                        assertEquals(1, pub.qos());
                                        assertFalse(pub.dup());
                                        firstPid.set(pub.packetId());
                                        // 模拟断连（不回 PUBACK）
                                    }
                                    // 重连：应直接收到 DUP=1 同 packetId 重发，而不是重发 SUBSCRIBE
                                    try (Socket s = listener.accept()) {
                                        s.setTcpNoDelay(true);
                                        BufferedInputStream in =
                                                new BufferedInputStream(s.getInputStream());
                                        MqttPacket.Connect conn =
                                                assertInstanceOf(
                                                        MqttPacket.Connect.class,
                                                        MqttPacketCodec.decode(
                                                                in,
                                                                MqttPacketCodec
                                                                        .DEFAULT_MAX_PACKET_SIZE));
                                        assertFalse(conn.cleanSession());
                                        // sessionPresent=true
                                        writePacket(s, new MqttPacket.ConnAck(true, 0));

                                        MqttPacket next =
                                                MqttPacketCodec.decode(
                                                        in,
                                                        MqttPacketCodec.DEFAULT_MAX_PACKET_SIZE);
                                        if (next instanceof MqttPacket.Subscribe) {
                                            sawSubscribeOnReconnect.set(true);
                                            next =
                                                    MqttPacketCodec.decode(
                                                            in,
                                                            MqttPacketCodec
                                                                    .DEFAULT_MAX_PACKET_SIZE);
                                        }
                                        MqttPacket.Publish resent =
                                                assertInstanceOf(MqttPacket.Publish.class, next);
                                        assertEquals(firstPid.get(), resent.packetId());
                                        assertTrue(resent.dup(), "重连重发应置 DUP=1");
                                        writePacket(s, MqttPacket.Ack.pubAck(resent.packetId()));
                                        Thread.sleep(200);
                                    }
                                } catch (Throwable t) {
                                    serverError.set(t);
                                }
                            });
            try (MqttClient client =
                    new MqttClient(
                            MqttClientOptions.of(
                                            "127.0.0.1", listener.getLocalPort(), "persist-cli")
                                    .withCleanSession(false)
                                    .withAutoReconnect(true)
                                    .withKeepAliveSeconds(0)
                                    .withConnectTimeout(5_000))) {
                client.connect();
                assertEquals(1, client.subscribe("persist/cli", 1));
                // publish 同步等待 PUBACK：首次断连后在自动重连收到 PUBACK 前不应返回
                client.publish("persist/cli", "hello".getBytes(StandardCharsets.UTF_8), 1, false);
                assertTrue(client.sessionPresent());
                assertFalse(sawSubscribeOnReconnect.get(), "sessionPresent=true 时不应重复发送 SUBSCRIBE");
            }
            serverThread.join(8_000);
            assertFalse(serverThread.isAlive(), "脚本服务端线程未正常完成");
            if (serverError.get() != null) fail("脚本服务端断言失败", serverError.get());
        }
    }

    @Test
    void persistentClientFailsInflightFutureFastWhenReconnectSessionLost() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            AtomicInteger sentPid = new AtomicInteger(-1);
            AtomicReference<Throwable> serverError = new AtomicReference<>();
            Thread serverThread =
                    Thread.ofVirtual()
                            .start(() -> {
                                try {
                                    // 首次连接：收到 QoS1 PUBLISH 后不回 PUBACK 直接断开
                                    try (Socket s = listener.accept()) {
                                        s.setTcpNoDelay(true);
                                        BufferedInputStream in =
                                                new BufferedInputStream(s.getInputStream());
                                        assertInstanceOf(
                                                MqttPacket.Connect.class,
                                                MqttPacketCodec.decode(
                                                        in,
                                                        MqttPacketCodec.DEFAULT_MAX_PACKET_SIZE));
                                        writePacket(s, new MqttPacket.ConnAck(false, 0));
                                        MqttPacket.Publish pub =
                                                assertInstanceOf(
                                                        MqttPacket.Publish.class,
                                                        MqttPacketCodec.decode(
                                                                in,
                                                                MqttPacketCodec
                                                                        .DEFAULT_MAX_PACKET_SIZE));
                                        sentPid.set(pub.packetId());
                                    }
                                    // 自动重连：Broker 会话已丢失，回 sessionPresent=false
                                    try (Socket s = listener.accept()) {
                                        s.setTcpNoDelay(true);
                                        BufferedInputStream in =
                                                new BufferedInputStream(s.getInputStream());
                                        assertInstanceOf(
                                                MqttPacket.Connect.class,
                                                MqttPacketCodec.decode(
                                                        in,
                                                        MqttPacketCodec.DEFAULT_MAX_PACKET_SIZE));
                                        writePacket(s, new MqttPacket.ConnAck(false, 0));
                                        Thread.sleep(400);
                                    }
                                } catch (Throwable t) {
                                    serverError.set(t);
                                }
                            });
            AtomicReference<Throwable> publishResult = new AtomicReference<>();
            try (MqttClient client =
                    new MqttClient(
                            MqttClientOptions.of(
                                            "127.0.0.1", listener.getLocalPort(), "persist-lose")
                                    .withCleanSession(false)
                                    .withAutoReconnect(true)
                                    .withKeepAliveSeconds(0)
                                    .withConnectTimeout(6_000))) {
                client.connect();
                Thread pubThread =
                        Thread.ofVirtual()
                                .start(() -> {
                                    try {
                                        client.publish(
                                                "session/lost",
                                                "m".getBytes(StandardCharsets.UTF_8),
                                                1,
                                                false);
                                        publishResult.set(null);
                                    } catch (Throwable t) {
                                        publishResult.set(t);
                                    }
                                });
                // 若不失败未恢复的 ackFutures，publish 会一直阻塞到 6s connectTimeout
                pubThread.join(4_000);
                assertFalse(pubThread.isAlive(), "会话未恢复时在途 publish 应立即失败而非干等超时");
                Throwable err = publishResult.get();
                assertInstanceOf(IllegalStateException.class, err);
                assertFalse(String.valueOf(err.getMessage()).contains("超时"), "不应是超时失败: " + err);
                assertTrue(sentPid.get() > 0);
                assertFalse(client.sessionPresent());
            }
            serverThread.join(3_000);
            assertFalse(serverThread.isAlive(), "脚本服务端线程未正常结束");
            if (serverError.get() != null) fail("脚本服务端断言失败", serverError.get());
        }
    }

    @Test
    void persistentClientAgainstEmbeddedBrokerReceivesOfflineMessagesAfterReconnect()
            throws Exception {
        MqttBrokerConfig cfg = MqttBrokerConfig.defaults().withPort(0);
        try (MqttServer broker = new MqttServer(cfg)) {
            broker.start();
            MqttClientOptions subOpts =
                    MqttClientOptions.of("127.0.0.1", broker.port(), "emb-persist-sub")
                            .withCleanSession(false)
                            .withKeepAliveSeconds(0)
                            .withConnectTimeout(4_000);
            MqttClientOptions pubOpts =
                    MqttClientOptions.of("127.0.0.1", broker.port(), "emb-persist-pub")
                            .withKeepAliveSeconds(0)
                            .withConnectTimeout(4_000);
            try (MqttClient sub = new MqttClient(subOpts);
                    MqttClient pub = new MqttClient(pubOpts)) {
                LinkedBlockingQueue<MqttPacket.Publish> received = new LinkedBlockingQueue<>();
                sub.setMessageListener(
                        (t, b) -> received.offer(new MqttPacket.Publish(t, b, 0, 0, false, false)));
                sub.connect();
                assertFalse(sub.sessionPresent());
                pub.connect();
                assertEquals(1, sub.subscribe("emb/offline", 1));

                // 断连后 Broker 保留订阅；期间发布 qos1 消息入离线队列
                sub.disconnect();
                long deadline = System.currentTimeMillis() + 2_000;
                while (broker.sessionCount() != 1 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(1, broker.sessionCount(), "仅发布者在线（订阅者已离线保留持久会话）");
                pub.publish("emb/offline", "off1".getBytes(StandardCharsets.UTF_8), 1, false);

                // 重连：sessionPresent=true，不重新订阅即可收到离线消息
                sub.connect();
                assertTrue(sub.sessionPresent(), "嵌入式 Broker 持久会话重连应回 sessionPresent=true");
                MqttPacket.Publish msg = received.poll(4, TimeUnit.SECONDS);
                assertNotNull(msg);
                assertEquals("emb/offline", msg.topic());
                assertArrayEquals("off1".getBytes(StandardCharsets.UTF_8), msg.payload());
            }
        }
    }

    private static void writeRaw(Socket s, byte[] bytes) throws IOException {
        s.getOutputStream().write(bytes);
        s.getOutputStream().flush();
    }

    private static void writePacket(Socket s, MqttPacket packet) throws IOException {
        writeRaw(s, MqttPacketCodec.encode(packet));
    }

    /** 接受一个脚本化连接并读取其首帧 CONNECT（TCP_NODELAY 已打开）。 */
    private static Socket acceptAndReadConnect(ServerSocket listener) throws IOException {
        Socket s = listener.accept();
        s.setTcpNoDelay(true);
        BufferedInputStream in = new BufferedInputStream(s.getInputStream());
        assertInstanceOf(
                MqttPacket.Connect.class,
                MqttPacketCodec.decode(in, MqttPacketCodec.DEFAULT_MAX_PACKET_SIZE));
        return s;
    }
}
