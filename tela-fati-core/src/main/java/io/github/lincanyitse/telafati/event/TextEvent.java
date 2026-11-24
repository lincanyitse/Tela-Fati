package io.github.lincanyitse.telafati.event;

/**
 * 携带文本载荷的事件：识别结果（ASR）、生成增量（LLM）等。
 * 供流式接口的默认桥接方法按文本收集。
 */
public interface TextEvent {

    String text();
}
