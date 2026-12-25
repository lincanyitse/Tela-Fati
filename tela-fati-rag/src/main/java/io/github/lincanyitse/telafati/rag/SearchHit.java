package io.github.lincanyitse.telafati.rag;

import java.util.Map;

/** 向量检索的一条命中：记录 ID、相似度分数与元数据。 */
public record SearchHit(String id, float score, Map<String, Object> metadata) {

    public SearchHit {
        if (id == null) id = "";
        metadata = RagMetadata.copy(metadata);
    }
}
