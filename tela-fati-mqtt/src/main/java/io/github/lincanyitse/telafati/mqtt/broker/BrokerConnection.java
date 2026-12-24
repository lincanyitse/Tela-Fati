package io.github.lincanyitse.telafati.mqtt.broker;

import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;

/** Broker 会话状态机与底层网络连接之间的最小通道（由 {@code MqttServer} 的连接实现）。 */
interface BrokerConnection {

    /**
     * 尝试写出一个报文；写失败时关闭底层连接并返回 {@code false}。
     *
     * @param packet 待写报文
     * @return 是否成功写出
     */
    boolean tryWrite(MqttPacket packet);

    /**
     * @return 连接是否已关闭
     */
    boolean isClosed();

    /** 关闭底层 socket（连接读线程退出后仍会执行完整清理流程）。 */
    void closeConnection();

    /** 被同 clientId 新连接接管时关闭底层连接，并标记为被取代（清理时不触发遗嘱发布）。 */
    void closeSuperseded();
}
