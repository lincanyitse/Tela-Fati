package io.github.lincanyitse.telafati.mqtt;

/** QoS 发布确认进度状态（用于内存 inflight 追踪与诊断）。 */
public enum ConfirmStatus {
    /** 已发出或刚收到 PUBLISH，等待后续确认。 */
    PUBLISH,
    /** QoS 1 已收到或发出 PUBACK。 */
    PUBACKED,
    /** QoS 2 已收到或发出 PUBREC。 */
    PUBREC,
    /** QoS 2 已发出或收到 PUBREL。 */
    PUBREL,
    /** QoS 2 已完成 PUBCOMP 握手。 */
    PUBCOMP
}
