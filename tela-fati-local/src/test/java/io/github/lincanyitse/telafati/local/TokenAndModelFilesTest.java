package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TokenAndModelFilesTest {

    @Test
    void secMsGecMatchesUpstreamReferenceVectors() {
        assertEquals(
                "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2",
                EdgeTtsToken.generateSecMsGec(1700000000.0));
        assertEquals(
                "8E6FF20DA694EA49-3B9CB0DCA2F8B77659CF638F9A4BD26EED06CBE469E66E1D8B48DCA15494A038",
                EdgeTtsToken.generateSecMsGec(1766500000.0));
    }

    @Test
    void modelFilesSkipsLfsPointersAndPrefersRealInt8(@TempDir Path dir) throws Exception {
        byte[] lfsPointer = new byte[133];
        Files.write(dir.resolve("encoder.int8.onnx"), lfsPointer);
        byte[] realModel = new byte[4096];
        Files.write(dir.resolve("encoder-epoch-99.onnx"), realModel);
        Files.writeString(dir.resolve("tokens.txt"), "a b c\n");

        String found = ModelFiles.requireModel(dir, "encoder");
        assertTrue(found.endsWith("encoder-epoch-99.onnx"), "应跳过 LFS 指针选真实模型: " + found);
        assertTrue(ModelFiles.requireText(dir, "tokens.txt").endsWith("tokens.txt"));

        Files.write(dir.resolve("encoder.int8.onnx"), realModel);
        assertTrue(
                ModelFiles.requireModel(dir, "encoder").endsWith("encoder.int8.onnx"),
                "真实 int8 优先");

        assertThrows(
                IllegalArgumentException.class, () -> ModelFiles.requireText(dir, "missing.txt"));
    }

    @Test
    void edgeTtsSplitAndSanitizeBehaves() {
        String cleaned = EdgeTtsEngine.sanitize("你好\u0001世界\u000b啊");
        assertFalse(cleaned.contains("\u0001"));
        String longText = "你好世界 ".repeat(1500);
        var parts = EdgeTtsEngine.split(longText);
        assertTrue(parts.size() > 1);
        for (String p : parts) {
            assertTrue(p.getBytes(StandardCharsets.UTF_8).length <= 4100);
        }
    }
}
