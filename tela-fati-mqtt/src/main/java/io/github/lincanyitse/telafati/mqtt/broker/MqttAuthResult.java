package io.github.lincanyitse.telafati.mqtt.broker;

/** MQTT 连接认证结果（拒绝时 {@code returnCode} 建议取 4 或 5）。 */
public record MqttAuthResult(boolean allowed, int returnCode, String reason) {

    public MqttAuthResult {
        if (allowed) {
            returnCode = 0;
        } else if (returnCode < 1 || returnCode > 5) {
            returnCode = 5;
        }
        if (reason == null) reason = "";
    }

    /**
     * @return 允许连接
     */
    public static MqttAuthResult allow() {
        return new MqttAuthResult(true, 0, "");
    }

    /**
     * 拒绝连接。
     *
     * @param returnCode CONNACK 拒绝返回码（4 用户名密码错误、5 未授权等，1~5 有效）
     * @param reason 拒绝原因说明（仅用于日志，不写入 3.1.1 CONNACK 报文）
     * @return 拒绝结果
     */
    public static MqttAuthResult reject(int returnCode, String reason) {
        return new MqttAuthResult(false, returnCode, reason);
    }
}
