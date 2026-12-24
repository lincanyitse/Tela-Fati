package io.github.lincanyitse.telafati.mqtt.broker;

import java.net.InetSocketAddress;

/**
 * MQTT CONNECT 认证上下文。
 *
 * @param clientId 客户端标识
 * @param username 用户名（未携带为 {@code null}）
 * @param password 密码字节（未携带为 {@code null}）
 * @param remoteAddress 客户端远端地址
 */
public record MqttAuthContext(
        String clientId, String username, byte[] password, InetSocketAddress remoteAddress) {

    public MqttAuthContext {
        password = password == null ? null : password.clone();
    }

    @Override
    public byte[] password() {
        return password == null ? null : password.clone();
    }

    @Override
    public String toString() {
        return "MqttAuthContext[clientId="
                + clientId
                + ", username="
                + username
                + ", password="
                + (password == null ? "null" : "<redacted>")
                + ", remoteAddress="
                + remoteAddress
                + "]";
    }
}
