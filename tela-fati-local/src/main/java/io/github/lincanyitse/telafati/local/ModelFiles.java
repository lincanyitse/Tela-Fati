package io.github.lincanyitse.telafati.local;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 模型目录文件定位（引擎实现共用）。 */
public final class ModelFiles {

    private ModelFiles() {
    }

    /** 小文本文件（tokens.txt / keywords.txt 等，无大小下限）。 */
    public static String requireText(Path dir, String name) {
        Path file = dir.resolve(name);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("模型目录 " + dir + " 中缺少 " + name);
        }
        return file.toString();
    }

    /**
     * 按前缀定位 ONNX 模型文件：优先 int8，排除 LFS 指针（<1KB），
     * 兼容带 epoch/chunk 后缀的命名。
     */
    public static String requireModel(Path dir, String prefix) {
        try (var files = Files.list(dir)) {
            return files.map(path -> path.getFileName().toString())
                    .filter(name -> name.startsWith(prefix) && name.endsWith(".onnx"))
                    .filter(name -> dir.resolve(name).toFile().length() > 1024)
                    .sorted((a, b) -> Boolean.compare(
                            a.endsWith(".int8.onnx"), b.endsWith(".int8.onnx")) * -1)
                    .findFirst()
                    .map(name -> dir.resolve(name).toString())
                    .orElseThrow(() -> new IllegalArgumentException(
                            "模型目录 " + dir + " 中缺少 " + prefix + "*.onnx"));
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取模型目录 " + dir, e);
        }
    }
}
