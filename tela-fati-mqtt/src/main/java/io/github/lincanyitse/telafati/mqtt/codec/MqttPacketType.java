package io.github.lincanyitse.telafati.mqtt.codec;

/** MQTT 报文类型（固定头高 4 位，1~14）。 */
public enum MqttPacketType {
    /** 客户端请求连接。 */
    CONNECT(1, 0),
    /** 服务端连接确认。 */
    CONNACK(2, 0),
    /** 发布消息。 */
    PUBLISH(3, -1),
    /** QoS 1 发布确认。 */
    PUBACK(4, 0),
    /** QoS 2 发布收到。 */
    PUBREC(5, 0),
    /** QoS 2 发布释放。 */
    PUBREL(6, 2),
    /** QoS 2 发布完成。 */
    PUBCOMP(7, 0),
    /** 订阅请求。 */
    SUBSCRIBE(8, 2),
    /** 订阅确认。 */
    SUBACK(9, 0),
    /** 取消订阅。 */
    UNSUBSCRIBE(10, 2),
    /** 取消订阅确认。 */
    UNSUBACK(11, 0),
    /** 心跳请求。 */
    PINGREQ(12, 0),
    /** 心跳响应。 */
    PINGRESP(13, 0),
    /** 客户端正常断开通知。 */
    DISCONNECT(14, 0);

    private final int code;
    private final int fixedFlags;

    MqttPacketType(int code, int fixedFlags) {
        this.code = code;
        this.fixedFlags = fixedFlags;
    }

    /**
     * @return 固定头类型编码（1~14）
     */
    public int code() {
        return code;
    }

    /**
     * @return 非 PUBLISH 类型要求的固定低 4 位 flags（PUBLISH 返回 -1 表示动态计算）
     */
    public int fixedFlags() {
        return fixedFlags;
    }

    static MqttPacketType fromCode(int code) {
        for (MqttPacketType t : values()) {
            if (t.code == code) return t;
        }
        throw new MqttProtocolException("未知的 MQTT 报文类型编码: " + code);
    }
}
