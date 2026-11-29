package io.github.lincanyitse.telafati.local;

import java.nio.file.Files;
import java.nio.file.Path;

/** 模型目录文件定位(引擎实现共用)。 */
final class ModelFiles {

    private ModelFiles() {
    }

    /** 按候选名顺序返回第一个存在且非 LFS 指针的文件,均无则抛错。 */
    static String require(Path dir, String... candidates) {
        for (String name : candidates) {
            Path file = dir.resolve(name);
            if (Files.isRegularFile(file) && file.toFile().length() > 1024) {
                return file.toString();
            }
        }
        throw new IllegalArgumentException("模型目录 " + dir + " 中缺少 "
                + String.join(" / ", candidates));
    }

    /** 小文本文件(keywords.txt 等,无 1KB 下限)。 */
    static String requireText(Path dir, String name) {
        Path file = dir.resolve(name);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("模型目录 " + dir + " 中缺少 " + name);
        }
        return file.toString();
    }

    /**
     * 按前缀定位 ONNX 模型文件:优先 .int8.onnx,排除 LFS 指针(<1KB)。
     * 兼容带 epoch/chunk 后缀的命名(如 encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx)。
     */
    static String requireModel(Path dir, String prefix) {
        String found = findModel(dir, prefix, ".int8.onnx");
        if (found == null) {
            found = findModel(dir, prefix, ".onnx");
        }
        if (found == null) {
            throw new IllegalArgumentException("模型目录 " + dir + " 中缺少 " + prefix + "*.onnx");
        }
        return found;
    }

    private static String findModel(Path dir, String prefix, String suffix) {
        try (var files = Files.list(dir)) {
            return files.map(path -> path.getFileName().toString())
                    .filter(name -> name.startsWith(prefix) && name.endsWith(suffix))
                    .filter(name -> !name.endsWith(".int8.onnx") || suffix.endsWith(".int8.onnx"))
                    .filter(name -> dir.resolve(name).toFile().length() > 1024)
                    .sorted()
                    .findFirst()
                    .map(name -> dir.resolve(name).toString())
                    .orElse(null);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("无法读取模型目录 " + dir, e);
        }
    }
}
