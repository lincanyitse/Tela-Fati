package io.github.lincanyitse.telafati.mqtt.broker;

import io.github.lincanyitse.telafati.mqtt.ConfirmStatus;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import io.github.lincanyitse.telafati.mqtt.codec.MqttProtocolException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MQTT 3.1.1 会话状态（包级内部实现）：维护在途 QoS 1/2 出站消息、离线待投递队列与入站 QoS 2 去重表， 供 {@link MqttServer}
 * 在连接建立、断开与重试扫描时调用。所有可变状态由实例监视器保护，Socket 写出由调用方在锁外经 {@link BrokerConnection} 执行。
 */
final class BrokerSession {

    private static final System.Logger LOG = System.getLogger(BrokerSession.class.getName());

    /** ACK 处理结果：待写回报文与（PUBREL 阶段）需向订阅者投递的发布。 */
    record AckResult(MqttPacket toSend, MqttPacket.Publish deliverInbound) {
        static final AckResult NONE = new AckResult(null, null);
    }

    private record StoredMessage(String topic, byte[] payload, int qos, boolean retain) {
        StoredMessage {
            payload = payload == null ? new byte[0] : payload.clone();
        }
    }

    private static final class OutboundInflight {
        final String topic;
        final MqttPacket.Publish publish;
        final int qos;
        final int packetId;
        final boolean retain;
        ConfirmStatus stage;
        int attempts;
        long nextRetryAtMillis;

        OutboundInflight(
                MqttPacket.Publish publish,
                int qos,
                int packetId,
                boolean retain,
                ConfirmStatus stage,
                int attempts,
                long nextRetryAtMillis) {
            this.topic = publish.topic();
            this.publish = publish;
            this.qos = qos;
            this.packetId = packetId;
            this.retain = retain;
            this.stage = stage;
            this.attempts = attempts;
            this.nextRetryAtMillis = nextRetryAtMillis;
        }
    }

    private final String clientId;
    private final boolean persistent;
    private final MqttBrokerConfig config;
    private final ArrayDeque<StoredMessage> pendingQueue = new ArrayDeque<>();
    private final LinkedHashMap<Integer, OutboundInflight> inflight = new LinkedHashMap<>();
    private final LinkedHashMap<Integer, MqttPacket.Publish> inboundQos2 = new LinkedHashMap<>();

    private BrokerConnection connection;
    private boolean ready;
    private volatile boolean replaced;
    private int nextPacketId;
    private long offlineSinceMillis;

    BrokerSession(String clientId, boolean persistent, MqttBrokerConfig config) {
        this.clientId = clientId;
        this.persistent = persistent;
        this.config = config;
    }

    String clientId() {
        return clientId;
    }

    boolean isPersistent() {
        return persistent;
    }

    boolean isReplaced() {
        return replaced;
    }

    /** 标记会话被同 clientId 新会话取代并摘除现有连接，返回待关闭的旧连接。 */
    synchronized BrokerConnection markReplacedAndDetach() {
        replaced = true;
        BrokerConnection prev = connection;
        connection = null;
        ready = false;
        return prev;
    }

    synchronized boolean isOnline() {
        return connection != null && !connection.isClosed();
    }

    /** 返回当前就绪可写连接（重试扫描用），未就绪或离线返回 null。 */
    synchronized BrokerConnection readyConnection() {
        return ready && connection != null && !connection.isClosed() ? connection : null;
    }

    /** 把新连接挂到会话上（旧连接由调用方负责踢下线）；返回之前的连接（可能为 null）。 */
    synchronized BrokerConnection attach(BrokerConnection newConnection) {
        BrokerConnection prev = connection;
        connection = newConnection;
        ready = false;
        offlineSinceMillis = 0;
        return prev;
    }

    /** 连接断开时摘除；仅当传入连接仍是当前连接时返回 true（被接管旧连接的延迟清理返回 false）。 */
    synchronized boolean detach(BrokerConnection conn) {
        if (connection != conn) return false;
        connection = null;
        ready = false;
        offlineSinceMillis = System.currentTimeMillis();
        return true;
    }

    synchronized boolean isOfflineExpired(long now, long expiryMillis) {
        return expiryMillis > 0
                && connection == null
                && offlineSinceMillis > 0
                && now - offlineSinceMillis >= expiryMillis;
    }

    synchronized void discard() {
        pendingQueue.clear();
        inflight.clear();
        inboundQos2.clear();
    }

    synchronized boolean isCurrent(BrokerConnection conn) {
        return connection == conn && !replaced;
    }

    /**
     * 投递一条消息：在线且就绪时分配 packetId 写出并记入在途；持久会话离线（或刚接管尚未就绪窗口内）按上限入队。 持久会话 在途项一旦登记，即使本次 socket 写失败也保留在
     * in-flight 中，待连接断开重连后按原 packetId 重发（DUP=1）。
     */
    boolean deliver(String topic, byte[] payload, int qos, boolean retain) {
        BrokerConnection conn;
        MqttPacket toSend = null;
        int pid = 0;
        boolean inFlightFull = false;
        synchronized (this) {
            BrokerConnection current = connection;
            if (current != null && ready && !current.isClosed()) {
                conn = current;
                if (qos == 0) {
                    toSend = new MqttPacket.Publish(topic, payload, 0, 0, false, retain);
                } else {
                    pid = allocatePacketId();
                    if (pid <= 0) {
                        inFlightFull = true;
                    } else {
                        long now = System.currentTimeMillis();
                        MqttPacket.Publish pkt =
                                new MqttPacket.Publish(topic, payload, qos, pid, false, retain);
                        inflight.put(
                                pid,
                                new OutboundInflight(
                                        pkt,
                                        qos,
                                        pid,
                                        retain,
                                        ConfirmStatus.PUBLISH,
                                        0,
                                        now + config.retryIntervalMillis()));
                        toSend = pkt;
                    }
                }
            } else if (persistent && config.maxOfflineMessages() > 0) {
                // 离线 QoS0 不缓存。仅「连接仍存活但尚未 ready」的接管窗口才短暂入队；
                // 对端已关闭但 detach 尚未执行时，current 仍非 null，不能把 QoS0 误入离线队列。
                boolean attachWindow = current != null && !current.isClosed() && !ready;
                if (qos > 0 || attachWindow) {
                    enqueuePending(topic, payload, qos, retain);
                    return true;
                }
                return false;
            } else {
                return false;
            }
        }
        if (inFlightFull) {
            LOG.log(System.Logger.Level.WARNING, "MQTT 会话在途消息已满，关闭连接: " + clientId);
            conn.closeConnection();
            return false;
        }
        if (!conn.tryWrite(toSend)) {
            if (pid > 0 && !persistent) {
                synchronized (this) {
                    inflight.remove(pid);
                }
            }
            return false;
        }
        return true;
    }

    private void enqueuePending(String topic, byte[] payload, int qos, boolean retain) {
        int limit = config.maxOfflineMessages();
        if (pendingQueue.size() >= limit) {
            pendingQueue.pollFirst();
            LOG.log(
                    System.Logger.Level.WARNING,
                    "MQTT 持久会话离线队列已满（" + limit + "），丢弃最旧消息: " + clientId);
        }
        pendingQueue.addLast(new StoredMessage(topic, payload, qos, retain));
    }

    /**
     * 重连恢复：在本会话监视器内按原 packetId 重发在途 PUBLISH（DUP=1）/PUBREL、把离线队列逐条转成新投递并全部写出，最后才置
     * ready=true，保证恢复报文严格先于任何并发 deliver 写出。写失败时保持未就绪并返回 false（已转入 in-flight 的项保留待下次重连）。
     */
    synchronized boolean writeResumeAndMarkReady(long now) {
        BrokerConnection conn = connection;
        if (conn == null || conn.isClosed()) return false;
        List<MqttPacket> packets = new ArrayList<>();
        long firstRetry = now + config.retryIntervalMillis();
        for (OutboundInflight e : inflight.values()) {
            packets.add(retransmitPacket(e));
            e.nextRetryAtMillis = firstRetry;
        }
        while (!pendingQueue.isEmpty()) {
            StoredMessage next = pendingQueue.peekFirst();
            if (next.qos() == 0) {
                pendingQueue.pollFirst();
                packets.add(
                        new MqttPacket.Publish(
                                next.topic(), next.payload(), 0, 0, false, next.retain()));
                continue;
            }
            int pid = allocatePacketId();
            if (pid <= 0) {
                LOG.log(System.Logger.Level.WARNING, "MQTT 持久会话在途已满，剩余离线消息暂缓投递: " + clientId);
                break;
            }
            pendingQueue.pollFirst();
            MqttPacket.Publish pkt =
                    new MqttPacket.Publish(
                            next.topic(), next.payload(), next.qos(), pid, false, next.retain());
            inflight.put(
                    pid,
                    new OutboundInflight(
                            pkt,
                            next.qos(),
                            pid,
                            next.retain(),
                            ConfirmStatus.PUBLISH,
                            0,
                            firstRetry));
            packets.add(pkt);
        }
        for (MqttPacket pkt : packets) {
            if (!conn.tryWrite(pkt)) return false;
        }
        ready = true;
        return true;
    }

    /** 重试扫描：返回到期需重传的报文并推进指数退避；超过最大重试次数的条目移除并打 WARN。 */
    synchronized List<MqttPacket> collectRetryPackets(long now) {
        List<MqttPacket> out = new ArrayList<>();
        Iterator<Map.Entry<Integer, OutboundInflight>> it = inflight.entrySet().iterator();
        long cap = config.maxRetryIntervalMillis();
        while (it.hasNext()) {
            OutboundInflight e = it.next().getValue();
            if (e.nextRetryAtMillis > now) continue;
            int max = config.maxRetryAttempts();
            if (max > 0 && e.attempts >= max) {
                it.remove();
                LOG.log(
                        System.Logger.Level.WARNING,
                        "MQTT 在途消息重传 "
                                + max
                                + " 次仍未确认，丢弃: clientId="
                                + clientId
                                + " packetId="
                                + e.packetId);
                continue;
            }
            e.attempts++;
            long backoff = Math.min(cap, config.retryIntervalMillis());
            for (int i = 1; i < e.attempts && backoff < cap; i++) {
                backoff = Math.min(cap, backoff > cap / 2 ? cap : backoff * 2);
            }
            e.nextRetryAtMillis = now + backoff;
            out.add(retransmitPacket(e));
        }
        return out;
    }

    private static MqttPacket retransmitPacket(OutboundInflight e) {
        return e.stage == ConfirmStatus.PUBLISH
                ? new MqttPacket.Publish(
                        e.topic, e.publish.payload(), e.qos, e.packetId, true, e.retain)
                : MqttPacket.Ack.pubRel(e.packetId);
    }

    /** 记录入站 QoS 2 发布；仅当前挂接连接有权写入，返回 false 表示连接已被接管（调用方不应回 PUBREC）。 */
    synchronized boolean storeInboundQos2(BrokerConnection conn, MqttPacket.Publish pub) {
        if (connection != conn || replaced) return false;
        inboundQos2.putIfAbsent(pub.packetId(), pub);
        return true;
    }

    /** 处理入站 ACK 并推进本会话出站/入站状态机；非当前连接发来的 ACK 直接忽略。 */
    synchronized AckResult onAck(BrokerConnection conn, MqttPacket.Ack ack) {
        if (connection != conn || replaced) return AckResult.NONE;
        int pid = ack.packetId();
        switch (ack.type()) {
            case PUBACK, PUBCOMP -> {
                inflight.remove(pid);
                return AckResult.NONE;
            }
            case PUBREC -> {
                OutboundInflight e = inflight.get(pid);
                if (e != null && e.qos == 2) {
                    if (e.stage == ConfirmStatus.PUBLISH) e.stage = ConfirmStatus.PUBREL;
                    return new AckResult(MqttPacket.Ack.pubRel(pid), null);
                }
                return AckResult.NONE;
            }
            case PUBREL -> {
                MqttPacket.Publish stored = inboundQos2.remove(pid);
                return new AckResult(MqttPacket.Ack.pubComp(pid), stored);
            }
            default -> throw new MqttProtocolException("非法 ACK 类型: " + ack.type());
        }
    }

    private int allocatePacketId() {
        for (int i = 0; i < 0xFFFF; i++) {
            nextPacketId = nextPacketId >= 0xFFFF ? 1 : nextPacketId + 1;
            if (!inflight.containsKey(nextPacketId)) return nextPacketId;
        }
        return -1;
    }
}
