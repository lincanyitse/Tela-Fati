package io.github.lincanyitse.telafati.local;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/** 模型目录文件定位（优先真实 int8 模型，排除 Git LFS 指针小文件）。 */
public final class ModelFiles {

    private ModelFiles() {}

    /**
     * 要求目录下存在指定文本文件。
     *
     * @param dir 模型目录
     * @param name 文件名（如 {@code "tokens.txt"}）
     * @return 文件路径字符串
     * @throws IllegalArgumentException 文件不存在或目录不可读时
     */
    public static String requireText(Path dir, String name) {
        Path file = dir.resolve(name);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("模型目录 " + dir + " 中缺少 " + name);
        }
        return file.toString();
    }

    /**
     * 在目录中定位以 prefix 开头、{@code .onnx} 结尾的模型文件： 排除小于 1KB 的 Git LFS 指针文件，优先 int8 量化模型。
     *
     * @param dir 模型目录
     * @param prefix 文件名前缀（如 {@code "model"}、{@code "encoder"}）
     * @return 模型文件路径字符串
     * @throws IllegalArgumentException 目录不可读或无匹配模型时
     */
    public static String requireModel(Path dir, String prefix) {
        try (var files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString())
                    .filter(name -> name.startsWith(prefix) && name.endsWith(".onnx"))
                    .filter(name -> dir.resolve(name).toFile().length() > 1024)
                    .sorted(
                            Comparator.comparing((String name) -> !name.endsWith(".int8.onnx"))
                                    .thenComparing(n -> n))
                    .findFirst()
                    .map(name -> dir.resolve(name).toString())
                    .orElseThrow(() ->
                            new IllegalArgumentException(
                                    "模型目录 "
                                            + dir
                                            + " 中缺少 "
                                            + prefix
                                            + "*.onnx（注意排除 <1KB 的 LFS 指针文件）"));
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取模型目录 " + dir, e);
        }
    }
}
