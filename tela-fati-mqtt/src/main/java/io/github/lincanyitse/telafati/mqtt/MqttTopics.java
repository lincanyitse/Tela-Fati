package io.github.lincanyitse.telafati.mqtt;

/** MQTT 3.1.1 主题过滤器匹配工具（规范第 4.7 节：{@code +} 单层通配、{@code #} 多级通配、{@code $} 系统主题隔离）。 */
public final class MqttTopics {

    private MqttTopics() {}

    /**
     * 判断主题过滤器是否匹配一个具体主题名。
     *
     * @param filter 订阅过滤器（可含 {@code +} 与 {@code #}）
     * @param topic 消息主题名（不应包含通配符）
     * @return 匹配返回 {@code true}
     */
    public static boolean matches(String filter, String topic) {
        if (filter == null || filter.isEmpty() || topic == null || topic.isEmpty()) {
            return false;
        }
        if (topic.charAt(0) == '$' && (filter.charAt(0) == '#' || filter.charAt(0) == '+')) {
            return false;
        }
        String[] fParts = filter.split("/", -1);
        String[] tParts = topic.split("/", -1);
        for (int i = 0; i < fParts.length; i++) {
            String fp = fParts[i];
            if ("#".equals(fp)) {
                // '#' 必须是独立且最后一段，匹配当前层及其所有子孙层（含父级本身）
                return i == fParts.length - 1;
            }
            if (i >= tParts.length) {
                return false;
            }
            if (!"+".equals(fp) && !fp.equals(tParts[i])) {
                return false;
            }
        }
        return fParts.length == tParts.length;
    }

    /**
     * 校验订阅过滤器语法是否合法：非空、不含 NUL，{@code #} 只能独占最后一段，{@code +} 必须独占一段。
     *
     * @param filter 订阅过滤器
     * @return 合法返回 {@code true}
     */
    public static boolean isValidFilter(String filter) {
        if (filter == null || filter.isEmpty() || filter.indexOf('\0') >= 0) {
            return false;
        }
        String[] parts = filter.split("/", -1);
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.indexOf('#') >= 0 && !("#".equals(p) && i == parts.length - 1)) {
                return false;
            }
            if (p.indexOf('+') >= 0 && !"+".equals(p)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 校验发布主题名是否合法（非空、不含通配符与 NUL）。
     *
     * @param topic 主题名
     * @return 合法返回 {@code true}
     */
    public static boolean isValidPublishTopic(String topic) {
        return topic != null
                && !topic.isEmpty()
                && topic.indexOf('\0') < 0
                && topic.indexOf('#') < 0
                && topic.indexOf('+') < 0;
    }
}
