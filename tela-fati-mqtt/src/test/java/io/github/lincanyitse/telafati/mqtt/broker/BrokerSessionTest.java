package io.github.lincanyitse.telafati.mqtt.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class BrokerSessionTest {

    private static final class FakeConnection implements BrokerConnection {
        final List<MqttPacket> written = new ArrayList<>();
        final List<Boolean> readyDuringWrite = new ArrayList<>();
        BrokerSession owner;
        boolean failWrites;
        boolean closed;

        @Override
        public boolean tryWrite(MqttPacket packet) {
            readyDuringWrite.add(owner.readyConnection() == this);
            if (failWrites) {
                closed = true;
                return false;
            }
            written.add(packet);
            return true;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void closeConnection() {
            closed = true;
        }

        @Override
        public void closeSuperseded() {
            closed = true;
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void persistentInflightSurvivesWriteFailureAndResendsOnResume() {
        MqttBrokerConfig cfg = MqttBrokerConfig.defaults().withRetryPolicy(10_000, 30_000, 3);
        BrokerSession s = new BrokerSession("persist-w", true, cfg);
        FakeConnection c1 = new FakeConnection();
        c1.owner = s;
        s.attach(c1);
        assertTrue(s.writeResumeAndMarkReady(System.currentTimeMillis()));

        // 让本次 socket 写失败：在途项仍须保留，不能从 inflight 删除
        c1.failWrites = true;
        assertFalse(s.deliver("persist/t", bytes("m1"), 1, false));

        s.detach(c1);
        FakeConnection c2 = new FakeConnection();
        c2.owner = s;
        s.attach(c2);
        assertTrue(s.writeResumeAndMarkReady(System.currentTimeMillis()));
        assertEquals(1, c2.written.size());
        MqttPacket.Publish resent = (MqttPacket.Publish) c2.written.get(0);
        assertEquals(1, resent.qos());
        assertTrue(resent.dup(), "重连恢复重发须 DUP=1");
        assertEquals("persist/t", resent.topic());

        // 确认在途条目仍挂载在当前连接上：旧连接 PUBACK 无效，当前连接 PUBACK 后才真正移出
        s.onAck(c1, MqttPacket.Ack.pubAck(resent.packetId()));
        assertFalse(s.collectRetryPackets(System.currentTimeMillis() + 120_000).isEmpty());
        s.onAck(c2, MqttPacket.Ack.pubAck(resent.packetId()));
        assertTrue(s.collectRetryPackets(System.currentTimeMillis() + 120_000).isEmpty());
    }

    @Test
    void resumeWritesInflightThenQueueBeforeReadyAndFlushesAttachWindowQos0() {
        MqttBrokerConfig cfg = MqttBrokerConfig.defaults().withRetryPolicy(10_000, 30_000, 3);
        BrokerSession s = new BrokerSession("resume-order", true, cfg);
        FakeConnection c1 = new FakeConnection();
        c1.owner = s;
        s.attach(c1);
        assertTrue(s.writeResumeAndMarkReady(System.currentTimeMillis()));
        assertTrue(s.deliver("t", bytes("m1"), 1, false));
        MqttPacket.Publish first = (MqttPacket.Publish) c1.written.get(0);

        // 离线期间：QoS1 入队、QoS0 丢弃
        s.detach(c1);
        assertTrue(s.deliver("t", bytes("m2"), 1, false));
        assertFalse(s.deliver("t", bytes("offline-q0"), 0, false));

        // 已接管但尚未就绪窗口：QoS0 也应短暂入队，由本次 resume 排出而不是直接丢弃
        FakeConnection c2 = new FakeConnection();
        c2.owner = s;
        s.attach(c2);
        assertNull(s.readyConnection());
        assertTrue(s.deliver("t", bytes("attach-q0"), 0, false));

        assertTrue(s.writeResumeAndMarkReady(System.currentTimeMillis()));
        assertSame(c2, s.readyConnection(), "恢复包写完后会话应就绪");
        assertEquals(List.of(false, false, false), c2.readyDuringWrite, "恢复写出期间 ready 必须保持 false");

        assertEquals(3, c2.written.size());
        MqttPacket.Publish r0 = (MqttPacket.Publish) c2.written.get(0);
        MqttPacket.Publish r1 = (MqttPacket.Publish) c2.written.get(1);
        MqttPacket.Publish r2 = (MqttPacket.Publish) c2.written.get(2);
        assertEquals("m1", new String(r0.payload(), StandardCharsets.UTF_8));
        assertEquals(first.packetId(), r0.packetId());
        assertTrue(r0.dup());
        assertEquals("m2", new String(r1.payload(), StandardCharsets.UTF_8));
        assertFalse(r1.dup());
        assertNotEquals(first.packetId(), r1.packetId());
        assertEquals(1, r1.qos());
        assertEquals("attach-q0", new String(r2.payload(), StandardCharsets.UTF_8));
        assertEquals(0, r2.qos());
        assertEquals(0, r2.packetId());

        // QoS0 不进入在途，剩余两条 QoS1 各确认一次后在途清空
        s.onAck(c2, MqttPacket.Ack.pubAck(r0.packetId()));
        s.onAck(c2, MqttPacket.Ack.pubAck(r1.packetId()));
        assertTrue(s.collectRetryPackets(System.currentTimeMillis() + 120_000).isEmpty());
    }

    @Test
    void closedConnectionDoesNotQueueOfflineQos0BeforeDetach() {
        MqttBrokerConfig cfg = MqttBrokerConfig.defaults().withRetryPolicy(10_000, 30_000, 3);
        BrokerSession s = new BrokerSession("close-window", true, cfg);
        FakeConnection c1 = new FakeConnection();
        c1.owner = s;
        s.attach(c1);
        assertTrue(s.writeResumeAndMarkReady(System.currentTimeMillis()));

        // 对端已断开但 cleanup/detach 尚未执行：QoS0 必须丢弃，不能误入离线队列
        c1.closed = true;
        assertFalse(s.deliver("t", bytes("late-q0"), 0, false));
        assertTrue(s.deliver("t", bytes("late-q1"), 1, false));

        s.detach(c1);
        FakeConnection c2 = new FakeConnection();
        c2.owner = s;
        s.attach(c2);
        assertTrue(s.writeResumeAndMarkReady(System.currentTimeMillis()));
        assertEquals(1, c2.written.size());
        MqttPacket.Publish resumed = (MqttPacket.Publish) c2.written.get(0);
        assertEquals("late-q1", new String(resumed.payload(), StandardCharsets.UTF_8));
        assertEquals(1, resumed.qos());
    }

    @Test
    void supersededConnectionCannotMutateSessionState() {
        MqttBrokerConfig cfg = MqttBrokerConfig.defaults().withRetryPolicy(10_000, 30_000, 3);
        BrokerSession s = new BrokerSession("sup", true, cfg);
        FakeConnection oldConn = new FakeConnection();
        oldConn.owner = s;
        s.attach(oldConn);
        assertTrue(s.writeResumeAndMarkReady(System.currentTimeMillis()));

        FakeConnection newConn = new FakeConnection();
        newConn.owner = s;
        s.attach(newConn);
        assertTrue(s.writeResumeAndMarkReady(System.currentTimeMillis()));
        assertTrue(s.deliver("t", bytes("out"), 1, false));
        int pid = ((MqttPacket.Publish) newConn.written.get(0)).packetId();

        // 旧连接迟到的 PUBACK / 入站 QoS2 不应作用于新连接挂接的会话
        s.onAck(oldConn, MqttPacket.Ack.pubAck(pid));
        assertFalse(s.collectRetryPackets(System.currentTimeMillis() + 120_000).isEmpty());
        assertFalse(
                s.storeInboundQos2(
                        oldConn, new MqttPacket.Publish("t", bytes("stale"), 2, 77, false, false)));
        assertTrue(
                s.storeInboundQos2(
                        newConn, new MqttPacket.Publish("t", bytes("fresh"), 2, 77, false, false)));
        assertEquals(
                "fresh",
                new String(
                        s.onAck(newConn, MqttPacket.Ack.pubRel(77)).deliverInbound().payload(),
                        StandardCharsets.UTF_8));
    }
}
