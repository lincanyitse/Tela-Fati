package io.github.lincanyitse.telafati.rag;

import java.util.List;

/**
 * 重排 SPI：对粗召回候选按查询重打分并截断 topK。默认本地确定性融合实现见 {@link WeightedReranker}；可替换为 HTTP Rerank 客户端或交叉编码器实现。
 */
@FunctionalInterface
public interface Reranker {

    /**
     * 对候选重排。
     *
     * @param query 查询文本
     * @param candidates 粗召回候选（可为空列表）
     * @param topK 最多返回条数
     * @return 重排后的命中列表（大小不超过 topK）
     */
    List<KnowledgeHit> rerank(String query, List<KnowledgeHit> candidates, int topK);
}
