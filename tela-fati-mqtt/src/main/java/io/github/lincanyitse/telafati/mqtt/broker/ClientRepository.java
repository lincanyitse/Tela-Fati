package io.github.lincanyitse.telafati.mqtt.broker;

import java.util.List;

/** Broker 在线客户端仓储扩展接口。 */
public interface ClientRepository {

    /**
     * 会话接入回调。
     *
     * @param session 新建立的会话
     */
    void onConnect(MqttSession session);

    /**
     * 会话断开回调（实现须保证仅移除属于该会话实例的条目，避免同 clientId 重连场景误删新会话）。
     *
     * @param session 断开的会话实例
     */
    void onDisconnect(MqttSession session);

    /**
     * 按 clientId 查询在线会话。
     *
     * @param clientId 客户端标识
     * @return 在线会话或 {@code null}
     */
    MqttSession find(String clientId);

    /**
     * 当前在线会话快照列表。
     *
     * @return 只读列表
     */
    List<MqttSession> list();
}
