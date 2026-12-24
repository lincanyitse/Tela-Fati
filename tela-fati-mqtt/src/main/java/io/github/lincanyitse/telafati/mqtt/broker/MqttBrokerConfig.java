package io.github.lincanyitse.telafati.mqtt.broker;

import io.github.lincanyitse.telafati.mqtt.codec.MqttPacketCodec;

/**
 * 内嵌 Broker 配置。
 *
 * @param bindAddress TCP 监听绑定地址（默认 {@code 0.0.0.0}）
 * @param port TCP 监听端口（默认 1883；传 0 表示由系统分配随机端口，经 {@link MqttServer#port()} 读取）
 * @param maxPacketSize 单报文最大剩余字节数（默认 1 MiB）
 * @param maxConnections 最大并发连接数（默认 1024）
 * @param authenticator 认证器（{@code null} 默认全部放行）
 * @param connectTimeoutMillis 等待首个 CONNECT 报文的超时毫秒数（默认 10000）
 */
public record MqttBrokerConfig(
        String bindAddress,
        int port,
        int maxPacketSize,
        int maxConnections,
        MqttAuthenticator authenticator,
        int connectTimeoutMillis) {

    public MqttBrokerConfig {
        if (bindAddress == null || bindAddress.isBlank()) bindAddress = "0.0.0.0";
        if (port < 0 || port > 65535) throw new IllegalArgumentException("非法监听端口: " + port);
        if (maxPacketSize <= 0) maxPacketSize = MqttPacketCodec.DEFAULT_MAX_PACKET_SIZE;
        if (maxConnections <= 0) maxConnections = 1024;
        if (authenticator == null) authenticator = MqttAuthenticator.allowAll();
        if (connectTimeoutMillis <= 0) connectTimeoutMillis = 10_000;
    }

    /**
     * @return 默认配置（端口 1883、绑定所有网卡、1MiB 上限、匿名放行）
     */
    public static MqttBrokerConfig defaults() {
        return new MqttBrokerConfig(
                "0.0.0.0", 1883, MqttPacketCodec.DEFAULT_MAX_PACKET_SIZE, 1024, null, 10_000);
    }

    /**
     * 返回替换端口后的新配置。
     *
     * @param newPort 新监听端口
     * @return 新配置实例
     */
    public MqttBrokerConfig withPort(int newPort) {
        return new MqttBrokerConfig(
                bindAddress,
                newPort,
                maxPacketSize,
                maxConnections,
                authenticator,
                connectTimeoutMillis);
    }

    /**
     * 返回替换绑定地址后的新配置。
     *
     * @param newBindAddress 新绑定地址
     * @return 新配置实例
     */
    public MqttBrokerConfig withBindAddress(String newBindAddress) {
        return new MqttBrokerConfig(
                newBindAddress,
                port,
                maxPacketSize,
                maxConnections,
                authenticator,
                connectTimeoutMillis);
    }

    /**
     * 返回替换认证器后的新配置。
     *
     * @param newAuthenticator 新认证器（{@code null} 恢复默认放行）
     * @return 新配置实例
     */
    public MqttBrokerConfig withAuthenticator(MqttAuthenticator newAuthenticator) {
        return new MqttBrokerConfig(
                bindAddress,
                port,
                maxPacketSize,
                maxConnections,
                newAuthenticator,
                connectTimeoutMillis);
    }
}
