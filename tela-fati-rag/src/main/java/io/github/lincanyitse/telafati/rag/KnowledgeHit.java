package io.github.lincanyitse.telafati.rag;

/**
 * 一条知识检索命中（与下游语音智能体 {@code KnowledgeBase} 检索结果对齐）。
 *
 * @param id 命中的知识块/文档 ID
 * @param title 标题（可为空串）
 * @param text 命中的正文文本（可为空串）
 * @param score 相关性分数（越大越相关）
 */
public record KnowledgeHit(String id, String title, String text, double score) {

    public KnowledgeHit {
        id = id == null ? "" : id;
        title = title == null ? "" : title;
        text = text == null ? "" : text;
    }
}
