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
 * @param maxOfflineMessages 持久会话离线/未就绪期间待投递 QoS&gt;0 消息队列上限（默认 1024；0 表示不缓存，超出丢弃最旧）
 * @param retryIntervalMillis 在途 QoS 消息首次重传间隔毫秒数（默认 5000，最小 10）
 * @param maxRetryIntervalMillis 在途 QoS 消息指数退避上限毫秒数（默认 60000，不小于 {@code retryIntervalMillis}）
 * @param maxRetryAttempts 单条在途消息最大重传次数（默认 5；0 表示不限次数，负数按默认处理）
 * @param sessionExpiryMillis 持久会话离线空闲过期毫秒数（默认 0 永不过期；大于 0 时由后台扫描清理）
 */
public record MqttBrokerConfig(
        String bindAddress,
        int port,
        int maxPacketSize,
        int maxConnections,
        MqttAuthenticator authenticator,
        int connectTimeoutMillis,
        int maxOfflineMessages,
        long retryIntervalMillis,
        long maxRetryIntervalMillis,
        int maxRetryAttempts,
        long sessionExpiryMillis) {

    /** 默认离线消息队列上限。 */
    public static final int DEFAULT_MAX_OFFLINE_MESSAGES = 1024;

    /** 默认首次重传间隔（毫秒）。 */
    public static final long DEFAULT_RETRY_INTERVAL_MILLIS = 5_000L;

    /** 默认重传退避上限（毫秒）。 */
    public static final long DEFAULT_MAX_RETRY_INTERVAL_MILLIS = 60_000L;

    /** 默认单条消息最大重传次数（0 表示不限）。 */
    public static final int DEFAULT_MAX_RETRY_ATTEMPTS = 5;

    /** 默认持久会话离线过期毫秒数（0 表示永不过期）。 */
    public static final long DEFAULT_SESSION_EXPIRY_MILLIS = 0L;

    public MqttBrokerConfig {
        if (bindAddress == null || bindAddress.isBlank()) bindAddress = "0.0.0.0";
        if (port < 0 || port > 65535) throw new IllegalArgumentException("非法监听端口: " + port);
        if (maxPacketSize <= 0) maxPacketSize = MqttPacketCodec.DEFAULT_MAX_PACKET_SIZE;
        if (maxConnections <= 0) maxConnections = 1024;
        if (authenticator == null) authenticator = MqttAuthenticator.allowAll();
        if (connectTimeoutMillis <= 0) connectTimeoutMillis = 10_000;
        if (maxOfflineMessages < 0) maxOfflineMessages = DEFAULT_MAX_OFFLINE_MESSAGES;
        if (retryIntervalMillis < 10) retryIntervalMillis = 10;
        if (maxRetryIntervalMillis < retryIntervalMillis) {
            maxRetryIntervalMillis = retryIntervalMillis;
        }
        if (maxRetryAttempts < 0) maxRetryAttempts = DEFAULT_MAX_RETRY_ATTEMPTS;
        if (sessionExpiryMillis < 0) sessionExpiryMillis = 0;
    }

    /**
     * 兼容旧 6 参构造器：新增的持久会话与重传参数取默认值。
     *
     * @param bindAddress TCP 监听绑定地址
     * @param port TCP 监听端口
     * @param maxPacketSize 单报文最大剩余字节数
     * @param maxConnections 最大并发连接数
     * @param authenticator 认证器
     * @param connectTimeoutMillis 等待首个 CONNECT 报文的超时毫秒数
     */
    public MqttBrokerConfig(
            String bindAddress,
            int port,
            int maxPacketSize,
            int maxConnections,
            MqttAuthenticator authenticator,
            int connectTimeoutMillis) {
        this(
                bindAddress,
                port,
                maxPacketSize,
                maxConnections,
                authenticator,
                connectTimeoutMillis,
                DEFAULT_MAX_OFFLINE_MESSAGES,
                DEFAULT_RETRY_INTERVAL_MILLIS,
                DEFAULT_MAX_RETRY_INTERVAL_MILLIS,
                DEFAULT_MAX_RETRY_ATTEMPTS,
                DEFAULT_SESSION_EXPIRY_MILLIS);
    }

    /**
     * @return 默认配置（端口 1883、绑定所有网卡、1MiB 上限、匿名放行、1024 条离线队列、5 秒起指数退避重传最多 5 次、持久会话永不过期）
     */
    public static MqttBrokerConfig defaults() {
        return new MqttBrokerConfig(
                "0.0.0.0", 1883, MqttPacketCodec.DEFAULT_MAX_PACKET_SIZE, 1024, null, 10_000);
    }

    /** 内部统一重建入口（maxPacketSize/maxConnections/connectTimeoutMillis 沿用当前值）。 */
    private MqttBrokerConfig copy(
            String newBindAddress,
            int newPort,
            MqttAuthenticator newAuthenticator,
            int newMaxOfflineMessages,
            long newRetryIntervalMillis,
            long newMaxRetryIntervalMillis,
            int newMaxRetryAttempts,
            long newSessionExpiryMillis) {
        return new MqttBrokerConfig(
                newBindAddress,
                newPort,
                maxPacketSize,
                maxConnections,
                newAuthenticator,
                connectTimeoutMillis,
                newMaxOfflineMessages,
                newRetryIntervalMillis,
                newMaxRetryIntervalMillis,
                newMaxRetryAttempts,
                newSessionExpiryMillis);
    }

    /**
     * 返回替换端口后的新配置。
     *
     * @param newPort 新监听端口
     * @return 新配置实例
     */
    public MqttBrokerConfig withPort(int newPort) {
        return copy(
                bindAddress,
                newPort,
                authenticator,
                maxOfflineMessages,
                retryIntervalMillis,
                maxRetryIntervalMillis,
                maxRetryAttempts,
                sessionExpiryMillis);
    }

    /**
     * 返回替换绑定地址后的新配置。
     *
     * @param newBindAddress 新绑定地址
     * @return 新配置实例
     */
    public MqttBrokerConfig withBindAddress(String newBindAddress) {
        return copy(
                newBindAddress,
                port,
                authenticator,
                maxOfflineMessages,
                retryIntervalMillis,
                maxRetryIntervalMillis,
                maxRetryAttempts,
                sessionExpiryMillis);
    }

    /**
     * 返回替换认证器后的新配置。
     *
     * @param newAuthenticator 新认证器（{@code null} 恢复默认放行）
     * @return 新配置实例
     */
    public MqttBrokerConfig withAuthenticator(MqttAuthenticator newAuthenticator) {
        return copy(
                bindAddress,
                port,
                newAuthenticator,
                maxOfflineMessages,
                retryIntervalMillis,
                maxRetryIntervalMillis,
                maxRetryAttempts,
                sessionExpiryMillis);
    }

    /**
     * 返回替换持久会话离线队列上限后的新配置。
     *
     * @param newMaxOfflineMessages 离线队列上限（0 表示不缓存离线 QoS&gt;0 消息；负数按默认处理）
     * @return 新配置实例
     */
    public MqttBrokerConfig withMaxOfflineMessages(int newMaxOfflineMessages) {
        return copy(
                bindAddress,
                port,
                authenticator,
                newMaxOfflineMessages,
                retryIntervalMillis,
                maxRetryIntervalMillis,
                maxRetryAttempts,
                sessionExpiryMillis);
    }

    /**
     * 返回替换在途消息重传策略后的新配置。
     *
     * @param initialMillis 首次重传间隔毫秒数（最小 10）
     * @param maxMillis 指数退避上限毫秒数（不小于 {@code initialMillis}）
     * @param maxAttempts 单条消息最大重传次数（0 不限；负数按默认 5 处理）
     * @return 新配置实例
     */
    public MqttBrokerConfig withRetryPolicy(long initialMillis, long maxMillis, int maxAttempts) {
        return copy(
                bindAddress,
                port,
                authenticator,
                maxOfflineMessages,
                initialMillis,
                maxMillis,
                maxAttempts,
                sessionExpiryMillis);
    }

    /**
     * 返回替换持久会话离线过期时间后的新配置。
     *
     * @param expiryMillis 离线空闲过期毫秒数（0 永不过期）
     * @return 新配置实例
     */
    public MqttBrokerConfig withSessionExpiryMillis(long expiryMillis) {
        return copy(
                bindAddress,
                port,
                authenticator,
                maxOfflineMessages,
                retryIntervalMillis,
                maxRetryIntervalMillis,
                maxRetryAttempts,
                expiryMillis);
    }
}
