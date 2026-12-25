package io.github.lincanyitse.telafati.rag;

/**
 * 文本切块结果：属于哪个文档、第几块、块内文本与在原文中的起始字符偏移（便于溯源与增量更新）。
 *
 * @param id 块唯一 ID（如 {@code documentId#0}）
 * @param documentId 所属文档 ID
 * @param title 所属文档标题
 * @param text 块文本
 * @param index 块序号（从 0 开始）
 * @param startOffset 该块在原文中的起始字符偏移
 */
public record Chunk(
        String id, String documentId, String title, String text, int index, int startOffset) {

    public Chunk {
        id = id == null ? "" : id;
        documentId = documentId == null ? "" : documentId;
        title = title == null ? "" : title;
        text = text == null ? "" : text;
    }
}
