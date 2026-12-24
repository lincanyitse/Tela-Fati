package io.github.lincanyitse.telafati.mqtt.codec;

/** 客户端 CONNECT 协议名或协议级别不受支持（本模块仅支持 MQTT 3.1.1：{@code MQTT} level 4）时抛出。 */
public final class UnsupportedMqttVersionException extends MqttProtocolException {

    private final String protocolName;
    private final int protocolLevel;

    /**
     * @param protocolName 客户端携带的协议名
     * @param protocolLevel 客户端携带的协议级别
     */
    public UnsupportedMqttVersionException(String protocolName, int protocolLevel) {
        super("仅支持 MQTT 3.1.1（协议名 MQTT、级别 4），收到: " + protocolName + " / level " + protocolLevel);
        this.protocolName = protocolName;
        this.protocolLevel = protocolLevel;
    }

    /**
     * @return 客户端协议级别
     */
    public int protocolLevel() {
        return protocolLevel;
    }

    /**
     * @return 客户端协议名
     */
    public String protocolName() {
        return protocolName;
    }
}
