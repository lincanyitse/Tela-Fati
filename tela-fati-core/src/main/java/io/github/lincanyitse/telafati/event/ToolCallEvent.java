package io.github.lincanyitse.telafati.event;

import java.util.Objects;

/**
 * LLM 单次完整工具调用事件（流式分片参数聚合完成后发射一次）。
 *
 * <p>刻意不实现 {@link TextEvent}，避免 {@code StreamingLlmEngine#chat} 默认聚合时把工具参数 JSON 拼入正文文本；
 * 需要工具调用的调用方应消费 {@code chatStream} 返回的事件流并在流正常完成后据此执行工具。
 */
public final class ToolCallEvent extends TelaFatiEvent {

    private final String id;
    private final String name;
    private final String arguments;
    private final int index;

    /**
     * 创建工具调用事件。
     *
     * @param id 工具调用 ID（如 {@code call_xxx}；{@code null} 归一为空串）
     * @param name 函数名（{@code null} 归一为空串）
     * @param arguments 完整 JSON 参数字符串（{@code null} 归一为空串）
     * @param index 并行工具调用序号（对应 Chat Completions {@code index}）
     */
    public ToolCallEvent(String id, String name, String arguments, int index) {
        super(EventType.TOOL_CALL);
        this.id = id == null ? "" : id;
        this.name = name == null ? "" : name;
        this.arguments = arguments == null ? "" : arguments;
        this.index = index;
    }

    /**
     * @return 工具调用 ID
     */
    public String id() {
        return id;
    }

    /**
     * @return 函数名
     */
    public String name() {
        return name;
    }

    /**
     * @return 聚合完成的完整 JSON 参数字符串
     */
    public String arguments() {
        return arguments;
    }

    /**
     * @return 并行工具调用序号
     */
    public int index() {
        return index;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ToolCallEvent other)) return false;
        return index == other.index
                && id.equals(other.id)
                && name.equals(other.name)
                && arguments.equals(other.arguments);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, name, arguments, index);
    }

    @Override
    public String toString() {
        return "ToolCallEvent[index=" + index + ", id=" + id + ", name=" + name + "]";
    }
}
