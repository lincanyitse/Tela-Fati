package io.github.lincanyitse.telafati.mqtt.codec;

/** MQTT 协议报文格式非法或违反 MQTT 3.1.1 约束时抛出的异常。 */
public class MqttProtocolException extends RuntimeException {

    /**
     * @param message 错误说明
     */
    public MqttProtocolException(String message) {
        super(message);
    }

    /**
     * @param message 错误说明
     * @param cause 根因
     */
    public MqttProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
