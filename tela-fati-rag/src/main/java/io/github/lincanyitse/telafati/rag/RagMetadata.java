package io.github.lincanyitse.telafati.rag;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** RAG record 共用的元数据防御复制（null 归一为不可变空 Map）。 */
final class RagMetadata {

    private RagMetadata() {}

    static Map<String, Object> copy(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) return Map.of();
        return Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
}
