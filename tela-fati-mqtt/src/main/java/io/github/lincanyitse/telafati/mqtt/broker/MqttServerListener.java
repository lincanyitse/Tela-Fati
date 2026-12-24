package io.github.lincanyitse.telafati.mqtt.broker;

import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;

/** Broker 事件监听器（全部默认空实现，便于只覆写关心的回调）。 */
public interface MqttServerListener {

    /**
     * MQTT 会话完成握手并被接受后回调。
     *
     * @param session 活跃会话
     */
    default void onSessionOpened(MqttSession session) {}

    /**
     * MQTT 会话连接关闭并完成清理后回调（每次会话至多回调一次）。
     *
     * @param session 已关闭会话
     */
    default void onSessionClosed(MqttSession session) {}

    /**
     * 收到客户端发布的逻辑消息后回调（在 Broker 标准订阅投递之后调用；QoS 2 在 PUBREL 阶段触发一次）。
     *
     * @param session 来源会话
     * @param publish 收到的 PUBLISH 报文
     */
    default void onPublish(MqttSession session, MqttPacket.Publish publish) {}
}
