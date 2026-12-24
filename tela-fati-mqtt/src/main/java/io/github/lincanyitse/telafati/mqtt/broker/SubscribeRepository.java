package io.github.lincanyitse.telafati.mqtt.broker;

import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import java.util.List;

/** Broker 订阅关系仓储扩展接口（所有批量方法返回值顺序与数量必须与请求一一对应）。 */
public interface SubscribeRepository {

    /**
     * 处理一个客户端的一批订阅请求。
     *
     * @param clientId 客户端标识
     * @param filters 订阅项列表
     * @return 与 {@code filters} 等长等序的 SUBACK 返回码（0~2 或 0x80）
     */
    List<Integer> subscribe(String clientId, List<MqttPacket.TopicFilter> filters);

    /**
     * 处理一个客户端的一批取消订阅请求。
     *
     * @param clientId 客户端标识
     * @param filters 主题过滤器列表
     * @return 与 {@code filters} 等长的成功码列表（MQTT 3.1.1 恒为 0）
     */
    List<Integer> unsubscribe(String clientId, List<String> filters);

    /**
     * 查找匹配某发布主题的所有订阅者及生效 QoS（同一客户端多个重叠 filter 命中时合并为一条取最高订阅 QoS）。
     *
     * @param topic 发布主题名
     * @param publishQos 发布方 QoS
     * @return 匹配结果列表（每个在线/已注册 clientId 至多一条，生效 QoS 为 {@code min(publishQos, subQos)}）
     */
    List<TopicMatch> matches(String topic, int publishQos);

    /**
     * 清除某客户端的全部订阅关系。
     *
     * @param clientId 客户端标识
     */
    void clearClient(String clientId);

    /**
     * 单条主题匹配结果。
     *
     * @param clientId 订阅者客户端标识
     * @param qos 投递 QoS（已按发布 QoS 取 min）
     */
    record TopicMatch(String clientId, int qos) {}
}
