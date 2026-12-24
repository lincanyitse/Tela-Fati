package io.github.lincanyitse.telafati.mqtt.broker;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** 基于 {@link ConcurrentHashMap} 的线程安全内存客户端仓储（同 clientId 重连只保留最新连接）。 */
public final class InMemoryClientRepository implements ClientRepository {

    private final ConcurrentMap<String, MqttSession> sessions = new ConcurrentHashMap<>();

    @Override
    public void onConnect(MqttSession session) {
        if (session != null) sessions.put(session.clientId(), session);
    }

    @Override
    public void onDisconnect(MqttSession session) {
        if (session != null) {
            sessions.compute(
                    session.clientId(), (key, current) -> (current == session) ? null : current);
        }
    }

    @Override
    public MqttSession find(String clientId) {
        return clientId == null ? null : sessions.get(clientId);
    }

    @Override
    public List<MqttSession> list() {
        return List.copyOf(sessions.values());
    }
}
