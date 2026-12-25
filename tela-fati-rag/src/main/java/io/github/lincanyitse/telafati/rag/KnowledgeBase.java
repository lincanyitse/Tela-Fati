package io.github.lincanyitse.telafati.rag;

import java.util.List;

/** 知识库检索 SPI（与下游语音智能体 {@code esp32-agent-server} 的 {@code KnowledgeBase} 同名同签名，便于互换与适配）。 */
@FunctionalInterface
public interface KnowledgeBase {

    /**
     * 检索与查询最相关的资料。
     *
     * @param query 查询文本
     * @param topK 最多返回条数
     * @return 按相关性降序的命中列表
     */
    List<KnowledgeHit> search(String query, int topK);
}
