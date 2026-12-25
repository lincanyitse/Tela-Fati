package io.github.lincanyitse.telafati.rag;

import java.util.Map;
import java.util.Objects;

/** 一条待入库的知识文档：唯一 ID、标题、正文与可选元数据（构造时复制为不可变 Map）。 */
public record Document(String id, String title, String text, Map<String, Object> metadata) {

    public Document {
        Objects.requireNonNull(id, "id");
        title = title == null ? "" : title;
        text = text == null ? "" : text;
        metadata = RagMetadata.copy(metadata);
    }

    public Document(String id, String title, String text) {
        this(id, title, text, Map.of());
    }
}
