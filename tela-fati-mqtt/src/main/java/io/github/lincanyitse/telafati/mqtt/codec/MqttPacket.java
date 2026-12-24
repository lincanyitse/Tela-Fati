package io.github.lincanyitse.telafati.mqtt.codec;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * MQTT 3.1.1 协议报文密封接口（全部使用不可变 record，二进制载荷防御性拷贝）。 通过 {@link MqttPacketCodec} MqttPacketCodec} 编解码。
 */
public sealed interface MqttPacket
        permits MqttPacket.Connect,
                MqttPacket.ConnAck,
                MqttPacket.Publish,
                MqttPacket.Ack,
                MqttPacket.Subscribe,
                MqttPacket.SubAck,
                MqttPacket.Unsubscribe,
                MqttPacket.UnsubAck,
                MqttPacket.PingReq,
                MqttPacket.PingResp,
                MqttPacket.Disconnect {

    /**
     * 遗嘱消息（CONNECT 中声明，异常断开时由 Broker 代发）。
     *
     * @param topic 遗嘱主题
     * @param payload 遗嘱字节载荷（{@code null} 归一为空数组）
     * @param qos QoS（0~2）
     * @param retain 是否保留消息
     */
    record Will(String topic, byte[] payload, int qos, boolean retain) {
        public Will {
            topic = Objects.requireNonNull(topic, "topic");
            payload = payload == null ? new byte[0] : payload.clone();
            checkQos(qos);
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Will w
                    && qos == w.qos
                    && retain == w.retain
                    && topic.equals(w.topic)
                    && Arrays.equals(payload, w.payload);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(topic, qos, retain) + Arrays.hashCode(payload);
        }

        @Override
        public String toString() {
            return "Will[topic="
                    + topic
                    + ", payloadBytes="
                    + payload.length
                    + ", qos="
                    + qos
                    + ", retain="
                    + retain
                    + "]";
        }
    }

    /**
     * 客户端连接请求（固定协议名 {@code MQTT}、协议级别 4）。
     *
     * @param clientId 客户端标识
     * @param username 用户名（{@code null} 表示未携带 username 标志）
     * @param password 密码字节（{@code null} 表示未携带 password 标志）
     * @param cleanSession 是否清理会话
     * @param keepAlive 心跳秒数（0~65535）
     * @param will 遗嘱消息（{@code null} 表示无遗嘱）
     */
    record Connect(
            String clientId,
            String username,
            byte[] password,
            boolean cleanSession,
            int keepAlive,
            Will will)
            implements MqttPacket {
        public Connect {
            clientId = clientId == null ? "" : clientId;
            password = password == null ? null : password.clone();
            if (keepAlive < 0 || keepAlive > 0xFFFF) {
                throw new IllegalArgumentException("keepAlive 必须在 0..65535: " + keepAlive);
            }
        }

        /**
         * @return 是否携带 username 标志
         */
        public boolean hasUsername() {
            return username != null;
        }

        /**
         * @return 是否携带 password 标志
         */
        public boolean hasPassword() {
            return password != null;
        }

        @Override
        public byte[] password() {
            return password == null ? null : password.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Connect c
                    && cleanSession == c.cleanSession
                    && keepAlive == c.keepAlive
                    && clientId.equals(c.clientId)
                    && Objects.equals(username, c.username)
                    && Arrays.equals(password, c.password)
                    && Objects.equals(will, c.will);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    clientId, username, Arrays.hashCode(password), cleanSession, keepAlive, will);
        }

        @Override
        public String toString() {
            return "Connect[clientId="
                    + clientId
                    + ", username="
                    + username
                    + ", password="
                    + (password == null ? "null" : "<redacted>")
                    + ", cleanSession="
                    + cleanSession
                    + ", keepAlive="
                    + keepAlive
                    + ", will="
                    + will
                    + "]";
        }
    }

    /**
     * 连接确认。
     *
     * @param sessionPresent 会话已存在标志
     * @param returnCode 返回码（0 接受，1 协议版本不支持，2 标识符被拒，4 用户名密码错误，5 未授权）
     */
    record ConnAck(boolean sessionPresent, int returnCode) implements MqttPacket {
        public ConnAck {
            if (returnCode < 0 || returnCode > 5) {
                throw new IllegalArgumentException("非法 CONNACK returnCode: " + returnCode);
            }
        }
    }

    /**
     * 发布消息。
     *
     * @param topic 主题名（不含通配符）
     * @param payload 字节载荷（{@code null} 归一为空数组）
     * @param qos QoS（0~2）
     * @param packetId 报文标识（QoS 0 时必须为 0；QoS&gt;0 编码时须为 1~65535）
     * @param dup 重复标志（QoS 0 时必须为 false）
     * @param retain 保留标志
     */
    record Publish(String topic, byte[] payload, int qos, int packetId, boolean dup, boolean retain)
            implements MqttPacket {
        public Publish {
            topic = Objects.requireNonNull(topic, "topic");
            payload = payload == null ? new byte[0] : payload.clone();
            checkQos(qos);
            if (packetId < 0 || packetId > 0xFFFF) {
                throw new IllegalArgumentException("packetId 必须在 0..65535: " + packetId);
            }
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }

        /** 包内编码用直接访问底层数组（不 clone，调用方不得修改）。 */
        byte[] rawPayload() {
            return payload;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Publish p
                    && qos == p.qos
                    && packetId == p.packetId
                    && dup == p.dup
                    && retain == p.retain
                    && topic.equals(p.topic)
                    && Arrays.equals(payload, p.payload);
        }

        @Override
        public int hashCode() {
            return Objects.hash(topic, qos, packetId, dup, retain, Arrays.hashCode(payload));
        }

        @Override
        public String toString() {
            return "Publish[topic="
                    + topic
                    + ", payloadBytes="
                    + payload.length
                    + ", qos="
                    + qos
                    + ", packetId="
                    + packetId
                    + ", dup="
                    + dup
                    + ", retain="
                    + retain
                    + "]";
        }
    }

    /**
     * 发布确认类报文（PUBACK / PUBREC / PUBREL / PUBCOMP）。
     *
     * @param type 报文类型（仅限四种 ACK 类型）
     * @param packetId 报文标识（1~65535）
     */
    record Ack(MqttPacketType type, int packetId) implements MqttPacket {
        public Ack {
            Objects.requireNonNull(type, "type");
            if (type != MqttPacketType.PUBACK
                    && type != MqttPacketType.PUBREC
                    && type != MqttPacketType.PUBREL
                    && type != MqttPacketType.PUBCOMP) {
                throw new IllegalArgumentException("Ack 类型非法: " + type);
            }
            checkPacketId(packetId);
        }

        /**
         * @return 构造 PUBACK
         */
        public static Ack pubAck(int packetId) {
            return new Ack(MqttPacketType.PUBACK, packetId);
        }

        /**
         * @return 构造 PUBREC
         */
        public static Ack pubRec(int packetId) {
            return new Ack(MqttPacketType.PUBREC, packetId);
        }

        /**
         * @return 构造 PUBREL
         */
        public static Ack pubRel(int packetId) {
            return new Ack(MqttPacketType.PUBREL, packetId);
        }

        /**
         * @return 构造 PUBCOMP
         */
        public static Ack pubComp(int packetId) {
            return new Ack(MqttPacketType.PUBCOMP, packetId);
        }
    }

    /**
     * 单个订阅过滤器与请求 QoS。
     *
     * @param filter 主题过滤器
     * @param qos 请求 QoS（0~2）
     */
    record TopicFilter(String filter, int qos) {
        public TopicFilter {
            filter = Objects.requireNonNull(filter, "filter");
            checkQos(qos);
        }
    }

    /**
     * 订阅请求（列表顺序即 SUBACK 返回码顺序）。
     *
     * @param packetId 报文标识（1~65535）
     * @param subscriptions 订阅项列表（至少一项）
     */
    record Subscribe(int packetId, List<TopicFilter> subscriptions) implements MqttPacket {
        public Subscribe {
            checkPacketId(packetId);
            subscriptions = List.copyOf(Objects.requireNonNull(subscriptions, "subscriptions"));
            if (subscriptions.isEmpty()) {
                throw new IllegalArgumentException("SUBSCRIBE 至少包含一个订阅项");
            }
        }
    }

    /**
     * 订阅确认（返回码与 SUBSCRIBE 顺序一一对应）。
     *
     * @param packetId 报文标识（1~65535）
     * @param returnCodes 返回码列表（0/1/2 或 0x80 失败）
     */
    record SubAck(int packetId, List<Integer> returnCodes) implements MqttPacket {
        public SubAck {
            checkPacketId(packetId);
            returnCodes = List.copyOf(Objects.requireNonNull(returnCodes, "returnCodes"));
            if (returnCodes.isEmpty()) {
                throw new IllegalArgumentException("SUBACK 至少包含一个返回码");
            }
        }
    }

    /**
     * 取消订阅请求。
     *
     * @param packetId 报文标识（1~65535）
     * @param topics 主题过滤器列表（至少一项）
     */
    record Unsubscribe(int packetId, List<String> topics) implements MqttPacket {
        public Unsubscribe {
            checkPacketId(packetId);
            topics = List.copyOf(Objects.requireNonNull(topics, "topics"));
            if (topics.isEmpty()) {
                throw new IllegalArgumentException("UNSUBSCRIBE 至少包含一个主题");
            }
        }
    }

    /**
     * 取消订阅确认（MQTT 3.1.1 固定 body 仅 2 字节 packetId）。
     *
     * @param packetId 报文标识（1~65535）
     */
    record UnsubAck(int packetId) implements MqttPacket {
        public UnsubAck {
            checkPacketId(packetId);
        }
    }

    /** 心跳请求（{@code C0 00}）。 */
    record PingReq() implements MqttPacket {}

    /** 心跳响应（{@code D0 00}）。 */
    record PingResp() implements MqttPacket {}

    /** 正常断开通知（{@code E0 00}）。 */
    record Disconnect() implements MqttPacket {}

    private static void checkQos(int qos) {
        if (qos < 0 || qos > 2) {
            throw new IllegalArgumentException("MQTT QoS 必须在 0..2: " + qos);
        }
    }

    private static void checkPacketId(int packetId) {
        if (packetId < 1 || packetId > 0xFFFF) {
            throw new IllegalArgumentException("packetId 必须在 1..65535: " + packetId);
        }
    }
}
