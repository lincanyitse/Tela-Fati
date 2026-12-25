package io.github.lincanyitse.telafati.rag;

import java.util.List;
import java.util.Map;

/**
 * 向量存储 SPI：按唯一 ID 保存/删除浮点向量并能按余弦相似度检索 topK。
 *
 * <p>默认内存实现见 {@link InMemoryVectorStore}；外部向量库（Qdrant、Milvus、PGVector 等）可用自己的客户端实现本接口接入， Tela Fati
 * 自身不引入任何外部向量库依赖。实现需线程安全；{@link #close()} 默认空实现且应幂等。
 */
public interface VectorStore extends AutoCloseable {

    /**
     * 写入或覆盖一条向量记录。
     *
     * @param id 唯一 ID
     * @param vector 浮点向量
     * @param metadata 元数据（可为 null）
     */
    void add(String id, float[] vector, Map<String, Object> metadata);

    /** 批量写入（默认逐条调用 {@link #add}）。 */
    default void addAll(List<VectorRecord> records) {
        if (records == null) return;
        for (VectorRecord r : records) add(r.id(), r.vector(), r.metadata());
    }

    /**
     * 按 ID 删除记录。
     *
     * @param id 记录 ID
     * @return 存在并删除时返回 true
     */
    boolean remove(String id);

    /**
     * 按查询向量检索最相似的 topK 条记录（分数应为相似度，越大越相关；内存实现用余弦相似度）。
     *
     * @param query 查询向量
     * @param topK 最多返回条数
     * @return 按分数降序的命中列表
     */
    List<SearchHit> search(float[] query, int topK);

    /**
     * @return 当前记录数
     */
    int size();

    /** 清空全部记录。 */
    void clear();

    /** 释放资源（内存实现无需释放，默认空实现）。 */
    @Override
    default void close() {}
}
