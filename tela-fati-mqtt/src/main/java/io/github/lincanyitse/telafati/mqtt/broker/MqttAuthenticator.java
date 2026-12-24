package io.github.lincanyitse.telafati.mqtt.broker;

/** MQTT CONNECT 认证器扩展接口；实现应保持快速、无阻塞外部慢调用并线程安全。 */
@FunctionalInterface
public interface MqttAuthenticator {

    /**
     * 校验客户端连接凭据。
     *
     * @param context 认证上下文
     * @return 认证结果
     */
    MqttAuthResult authenticate(MqttAuthContext context);

    /**
     * @return 全部放行的默认认证器
     */
    static MqttAuthenticator allowAll() {
        return context -> MqttAuthResult.allow();
    }
}
