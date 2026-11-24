package io.github.lincanyitse.telafati.event;

import java.time.Instant;
import java.util.Objects;

/**
 * 事件基类：语音流水线（VAD → ASR → LLM → TTS）中流转的消息。
 * 不可变，带创建时间戳。
 */
public abstract class TelaFatiEvent {

    private final EventType type;
    private final Instant timestamp;

    protected TelaFatiEvent(EventType type) {
        this.type = Objects.requireNonNull(type, "type must not be null");
        this.timestamp = Instant.now();
    }

    public EventType type() {
        return type;
    }

    public Instant timestamp() {
        return timestamp;
    }
}
