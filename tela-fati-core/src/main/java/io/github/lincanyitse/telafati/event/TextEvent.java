package io.github.lincanyitse.telafati.event;

/** 携带文本内容的事件标记接口（LLM 增量、识别结果等），便于统一聚合文本。 */
public interface TextEvent {

    /**
     * @return 该事件携带的文本片段
     */
    String text();
}
