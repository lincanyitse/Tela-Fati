package io.github.lincanyitse.telafati.rag;

import java.util.Map;
import java.util.Objects;

/** 一条待写入向量存储的记录：唯一 ID、浮点向量与可选元数据（构造时复制为不可变 Map）。 */
public record VectorRecord(String id, float[] vector, Map<String, Object> metadata) {

    public VectorRecord {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(vector, "vector");
        vector = vector.clone();
        metadata = RagMetadata.copy(metadata);
    }

    @Override
    public float[] vector() {
        return vector.clone();
    }
}
