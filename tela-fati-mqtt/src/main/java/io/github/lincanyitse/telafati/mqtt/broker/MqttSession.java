package io.github.lincanyitse.telafati.mqtt.broker;

import java.net.InetSocketAddress;

/**
 * Broker 侧活跃客户端会话句柄（线程安全）。 业务方（如协议桥接网关）可通过 {@link #publish} 直接向该设备 socket 发送下行 PUBLISH
 * 报文，无需依赖客户端是否已订阅某个 topic。
 */
public final class MqttSession {

    /** 会话底层写通道回调（由 {@link MqttServer} 内部实现）。 */
    interface Transport {
        boolean publishToClient(String topic, byte[] payload, int qos, boolean retain);

        boolean isAlive();

        void closeByServer();
    }

    private final String clientId;
    private final InetSocketAddress remoteAddress;
    private final InetSocketAddress localAddress;
    private final Transport transport;

    MqttSession(
            String clientId,
            InetSocketAddress remoteAddress,
            InetSocketAddress localAddress,
            Transport transport) {
        this.clientId = clientId;
        this.remoteAddress = remoteAddress;
        this.localAddress = localAddress;
        this.transport = transport;
    }

    /**
     * @return 客户端标识
     */
    public String clientId() {
        return clientId;
    }

    /**
     * @return 客户端远端地址
     */
    public InetSocketAddress remoteAddress() {
        return remoteAddress;
    }

    /**
     * @return 服务端与该客户端通信的本端地址
     */
    public InetSocketAddress localAddress() {
        return localAddress;
    }

    /**
     * @return 连接当前是否存活可写
     */
    public boolean isConnected() {
        return transport.isAlive();
    }

    /**
     * 直接向该客户端 socket 发送一条 MQTT PUBLISH 报文（绕过订阅表匹配；QoS&gt;0 时自动分配本连接独立 packetId）。
     *
     * @param topic 主题名（不含通配符）
     * @param payload 载荷字节（{@code null} 视为空数组）
     * @param qos QoS（0~2）
     * @param retain 是否置 retain 标志
     * @return 成功写出返回 {@code true}，连接已断开或写出失败返回 {@code false}
     */
    public boolean publish(String topic, byte[] payload, int qos, boolean retain) {
        if (topic == null || topic.isEmpty() || qos < 0 || qos > 2) {
            throw new IllegalArgumentException("非法 PUBLISH 参数: topic=" + topic + ", qos=" + qos);
        }
        return transport.publishToClient(
                topic, payload == null ? new byte[0] : payload, qos, retain);
    }

    /** 由 Broker 主动关闭该会话底层连接（会话内部仍会执行幂等清理）。 */
    public void close() {
        transport.closeByServer();
    }
}
