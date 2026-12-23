package io.github.lincanyitse.telafati.local;

import com.k2fsa.sherpa.onnx.OfflinePunctuation;
import com.k2fsa.sherpa.onnx.OfflinePunctuationConfig;
import com.k2fsa.sherpa.onnx.OfflinePunctuationModelConfig;

/**
 * 基于本地 sherpa-onnx CT-Transformer 模型（{@link OfflinePunctuation}）的离线中文/英文标点恢复器。
 * 仅在真正构造本类实例时才加载模型文件；需要 sherpa native 运行库（通过 sherpa-onnx native jar 或系统库加载）。
 *
 * <p>线程安全：sherpa {@link OfflinePunctuation} 非线程安全，本类对 {@code addPunctuation} 加锁串行调用，{@code close}
 * 幂等释放。
 */
public final class SherpaPunctuationRestorer implements PunctuationRestorer {

    private final OfflinePunctuation punctuation;
    private boolean closed;

    /**
     * 加载指定 CT-Transformer ONNX 模型（CPU 单线程推理，适合短句低延迟后处理）。
     *
     * @param modelPath {@code model.onnx} 文件路径（CT-Transformer 标点模型）
     * @throws IllegalArgumentException modelPath 为空时
     */
    public SherpaPunctuationRestorer(String modelPath) {
        if (modelPath == null || modelPath.isBlank()) {
            throw new IllegalArgumentException(
                    "标点恢复已启用但未配置模型路径（请设置 tela.fati.punctuation.model-path 为 CT-Transformer model.onnx）");
        }
        OfflinePunctuationModelConfig modelConfig =
                OfflinePunctuationModelConfig.builder()
                        .setCtTransformer(modelPath.strip())
                        .setNumThreads(1)
                        .setProvider("cpu")
                        .build();
        OfflinePunctuationConfig config =
                OfflinePunctuationConfig.builder().setModel(modelConfig).build();
        this.punctuation = new OfflinePunctuation(config);
    }

    /**
     * 为一段文本补充标点；输入为 null 或纯空白时原样返回，不触发推理。
     *
     * @param text 原始文本
     * @return 补充标点后的文本
     */
    @Override
    public synchronized String addPunctuation(String text) {
        if (text == null || text.isBlank()) return text;
        if (closed) throw new IllegalStateException("标点恢复器已关闭");
        String out = punctuation.addPunctuation(text);
        return out != null ? out : text;
    }

    /** 幂等释放底层 sherpa 模型句柄（不可与 addPunctuation 并发调用）。 */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        punctuation.release();
    }
}
