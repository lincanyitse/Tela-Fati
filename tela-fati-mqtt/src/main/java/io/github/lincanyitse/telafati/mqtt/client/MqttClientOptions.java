package io.github.lincanyitse.telafati.mqtt.client;

import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import javax.net.ssl.SSLSocketFactory;

/**
 * MQTT 客户端不可变配置。
 *
 * @param host Broker 主机名或 IP
 * @param port Broker 端口（默认 1883）
 * @param clientId 客户端标识（不能为空）
 * @param username 用户名（{@code null} 不携带）
 * @param password 密码（{@code null} 不携带；不会出现在 toString 中）
 * @param cleanSession 是否清理会话（默认 true）
 * @param keepAliveSeconds 心跳秒数（默认 60；0 表示禁用心跳）
 * @param will 遗嘱消息（可空）
 * @param connectTimeoutMillis 连接与 ACK 等待超时毫秒（默认 10000）
 * @param autoReconnect 断线后是否自动指数退避重连（默认 false）
 * @param sslSocketFactory 自定义 TLS Socket 工厂（非空时使用 TLS 加密连接）
 */
public record MqttClientOptions(
        String host,
        int port,
        String clientId,
        String username,
        String password,
        boolean cleanSession,
        int keepAliveSeconds,
        MqttPacket.Will will,
        int connectTimeoutMillis,
        boolean autoReconnect,
        SSLSocketFactory sslSocketFactory) {

    public MqttClientOptions {
        if (host == null || host.isBlank()) throw new IllegalArgumentException("MQTT host 不能为空");
        if (port < 1 || port > 65535)
            throw new IllegalArgumentException("MQTT port 必须在 1..65535: " + port);
        if (clientId == null || clientId.isEmpty())
            throw new IllegalArgumentException("MQTT clientId 不能为空");
        if (keepAliveSeconds < 0 || keepAliveSeconds > 65535) {
            throw new IllegalArgumentException("keepAliveSeconds 必须在 0..65535");
        }
        if (connectTimeoutMillis <= 0) connectTimeoutMillis = 10_000;
    }

    /**
     * 创建基础配置。
     *
     * @param host Broker 主机
     * @param port Broker 端口
     * @param clientId 客户端标识
     * @return 配置实例
     */
    public static MqttClientOptions of(String host, int port, String clientId) {
        return new MqttClientOptions(
                host, port, clientId, null, null, true, 60, null, 10_000, false, null);
    }

    /**
     * 返回设置用户名后的新配置。
     *
     * @param newUsername 用户名
     * @return 新配置
     */
    public MqttClientOptions withUsername(String newUsername) {
        return new MqttClientOptions(
                host,
                port,
                clientId,
                newUsername,
                password,
                cleanSession,
                keepAliveSeconds,
                will,
                connectTimeoutMillis,
                autoReconnect,
                sslSocketFactory);
    }

    /**
     * 返回设置密码后的新配置。
     *
     * @param newPassword 密码
     * @return 新配置
     */
    public MqttClientOptions withPassword(String newPassword) {
        return new MqttClientOptions(
                host,
                port,
                clientId,
                username,
                newPassword,
                cleanSession,
                keepAliveSeconds,
                will,
                connectTimeoutMillis,
                autoReconnect,
                sslSocketFactory);
    }

    /**
     * 返回设置 keepAlive 秒数后的新配置。
     *
     * @param seconds 心跳秒数（0 关闭心跳）
     * @return 新配置
     */
    public MqttClientOptions withKeepAliveSeconds(int seconds) {
        return new MqttClientOptions(
                host,
                port,
                clientId,
                username,
                password,
                cleanSession,
                seconds,
                will,
                connectTimeoutMillis,
                autoReconnect,
                sslSocketFactory);
    }

    /**
     * 返回设置是否启用清理会话后的新配置（{@code false} 表示持久会话：断连后 Broker 保留订阅与离线消息）。
     *
     * @param enabled 是否清理会话（true 为临时会话）
     * @return 新配置
     */
    public MqttClientOptions withCleanSession(boolean enabled) {
        return new MqttClientOptions(
                host,
                port,
                clientId,
                username,
                password,
                enabled,
                keepAliveSeconds,
                will,
                connectTimeoutMillis,
                autoReconnect,
                sslSocketFactory);
    }

    /**
     * 返回设置是否自动重连后的新配置。
     *
     * @param enabled 是否自动重连
     * @return 新配置
     */
    public MqttClientOptions withAutoReconnect(boolean enabled) {
        return new MqttClientOptions(
                host,
                port,
                clientId,
                username,
                password,
                cleanSession,
                keepAliveSeconds,
                will,
                connectTimeoutMillis,
                enabled,
                sslSocketFactory);
    }

    /**
     * 返回设置连接/确认超时毫秒后的新配置。
     *
     * @param timeoutMillis 超时毫秒数
     * @return 新配置
     */
    public MqttClientOptions withConnectTimeout(int timeoutMillis) {
        return new MqttClientOptions(
                host,
                port,
                clientId,
                username,
                password,
                cleanSession,
                keepAliveSeconds,
                will,
                timeoutMillis,
                autoReconnect,
                sslSocketFactory);
    }

    /**
     * 返回设置 TLS Socket 工厂后的新配置（SSL 场景典型端口 8883）。
     *
     * @param factory {@link SSLSocketFactory} 实例
     * @return 新配置
     */
    public MqttClientOptions withSslSocketFactory(SSLSocketFactory factory) {
        return new MqttClientOptions(
                host,
                port,
                clientId,
                username,
                password,
                cleanSession,
                keepAliveSeconds,
                will,
                connectTimeoutMillis,
                autoReconnect,
                factory);
    }

    /**
     * 返回设置遗嘱后的新配置。
     *
     * @param newWill 遗嘱消息（可空）
     * @return 新配置
     */
    public MqttClientOptions withWill(MqttPacket.Will newWill) {
        return new MqttClientOptions(
                host,
                port,
                clientId,
                username,
                password,
                cleanSession,
                keepAliveSeconds,
                newWill,
                connectTimeoutMillis,
                autoReconnect,
                sslSocketFactory);
    }

    @Override
    public String toString() {
        return "MqttClientOptions[host="
                + host
                + ", port="
                + port
                + ", clientId="
                + clientId
                + ", username="
                + username
                + ", password="
                + (password == null ? "null" : "<redacted>")
                + ", cleanSession="
                + cleanSession
                + ", keepAliveSeconds="
                + keepAliveSeconds
                + "]";
    }
}
