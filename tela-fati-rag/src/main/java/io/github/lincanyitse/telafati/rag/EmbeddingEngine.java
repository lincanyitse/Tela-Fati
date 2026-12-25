package io.github.lincanyitse.telafati.rag;

import io.github.lincanyitse.telafati.engine.TelaEngine;
import java.util.ArrayList;
import java.util.List;

/**
 * 文本向量化引擎 SPI：把一段文本转成浮点向量（Embedding）。
 *
 * <p>实现类需保证线程安全（可被多个检索线程并发调用）。{@code close()} 幂等；关闭后再调用 {@code embed*} 抛 {@link
 * IllegalStateException}。错误信息不得包含 {@code api-key} 或 {@code Authorization} 等鉴权信息。
 */
public interface EmbeddingEngine extends TelaEngine {

    /**
     * 把单条文本转换为向量。
     *
     * @param text 输入文本（不得为 null）
     * @return 浮点向量
     */
    float[] embed(String text);

    /**
     * 批量把多条文本转换为向量，默认逐条调用 {@link #embed(String)}；网络引擎可覆写为批量 API 请求。
     *
     * @param texts 文本列表（不得为 null；元素为 null 时按空字符串处理）
     * @return 与输入顺序一一对应的向量列表
     */
    default List<float[]> embedBatch(List<String> texts) {
        List<float[]> out = new ArrayList<>(texts.size());
        for (String t : texts) {
            out.add(embed(t == null ? "" : t));
        }
        return out;
    }

    /**
     * 向量维度；未知或由服务端模型动态决定时返回 {@code -1}。
     *
     * @return 维度或 -1
     */
    int dimensions();
}
