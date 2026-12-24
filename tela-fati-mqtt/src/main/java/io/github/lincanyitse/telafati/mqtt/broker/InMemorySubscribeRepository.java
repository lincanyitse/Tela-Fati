package io.github.lincanyitse.telafati.mqtt.broker;

import io.github.lincanyitse.telafati.mqtt.MqttTopics;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacketCodec;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** 内存订阅仓储：按请求顺序返回等长结果，订阅路由按 {@code min(pubQos, subQos)} 计算投递 QoS。 */
public final class InMemorySubscribeRepository implements SubscribeRepository {

    private final ConcurrentMap<String, ConcurrentMap<String, Integer>> subscriptions =
            new ConcurrentHashMap<>();

    @Override
    public List<Integer> subscribe(String clientId, List<MqttPacket.TopicFilter> filters) {
        List<Integer> codes = new ArrayList<>(filters.size());
        if (clientId == null) {
            for (int i = 0; i < filters.size(); i++) codes.add(MqttPacketCodec.SUBACK_FAILURE);
            return codes;
        }
        ConcurrentMap<String, Integer> map =
                subscriptions.computeIfAbsent(clientId, k -> new ConcurrentHashMap<>());
        synchronized (map) {
            for (MqttPacket.TopicFilter tf : filters) {
                if (!MqttTopics.isValidFilter(tf.filter())) {
                    codes.add(MqttPacketCodec.SUBACK_FAILURE);
                } else {
                    map.put(tf.filter(), tf.qos());
                    codes.add(tf.qos());
                }
            }
        }
        return codes;
    }

    @Override
    public List<Integer> unsubscribe(String clientId, List<String> filters) {
        if (clientId != null) {
            ConcurrentMap<String, Integer> map = subscriptions.get(clientId);
            if (map != null) {
                synchronized (map) {
                    for (String f : filters) map.remove(f);
                }
            }
        }
        List<Integer> codes = new ArrayList<>(filters.size());
        for (int i = 0; i < filters.size(); i++) codes.add(0);
        return codes;
    }

    @Override
    public List<TopicMatch> matches(String topic, int publishQos) {
        List<TopicMatch> out = new ArrayList<>();
        if (topic == null || topic.isEmpty()) return out;
        for (Map.Entry<String, ConcurrentMap<String, Integer>> entry : subscriptions.entrySet()) {
            int bestQos = -1;
            ConcurrentMap<String, Integer> map = entry.getValue();
            for (Map.Entry<String, Integer> e : map.entrySet()) {
                if (MqttTopics.matches(e.getKey(), topic)) {
                    bestQos = Math.max(bestQos, e.getValue());
                }
            }
            if (bestQos >= 0) {
                out.add(new TopicMatch(entry.getKey(), Math.min(publishQos, bestQos)));
            }
        }
        return out;
    }

    @Override
    public void clearClient(String clientId) {
        if (clientId != null) subscriptions.remove(clientId);
    }
}
