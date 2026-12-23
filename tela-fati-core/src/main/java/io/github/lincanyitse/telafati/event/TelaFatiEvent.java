package io.github.lincanyitse.telafati.event;

import java.time.Instant;
import java.util.Objects;

/** TelaFati 事件基类：携带事件类型与创建时间戳，所有具体事件继承本类。 */
public abstract class TelaFatiEvent {

    private final EventType type;
    private final Instant timestamp;

    /**
     * @param type 事件类型，不能为空
     */
    protected TelaFatiEvent(EventType type) {
        this.type = Objects.requireNonNull(type, "type must not be null");
        this.timestamp = Instant.now();
    }

    /**
     * @return 事件类型
     */
    public EventType type() {
        return type;
    }

    /**
     * @return 事件创建时间（构造时刻）
     */
    public Instant timestamp() {
        return timestamp;
    }
}
