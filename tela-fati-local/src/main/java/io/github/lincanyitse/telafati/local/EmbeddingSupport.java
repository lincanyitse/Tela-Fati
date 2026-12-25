package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.json.Json;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Embedding 引擎共用的批量输入归一化与响应向量解析（包级私有）。 */
final class EmbeddingSupport {

    private EmbeddingSupport() {}

    /** 归一化批量输入：全部为 null/空串时返回 {@code null}（调用方应直接返回空向量，不发请求）；否则返回非 null 的输入列表。 */
    static List<String> normalizeInputs(List<String> texts) {
        List<String> inputs = new ArrayList<>(texts.size());
        boolean anyNonEmpty = false;
        for (String t : texts) {
            String s = t == null ? "" : t;
            if (!s.isEmpty()) anyNonEmpty = true;
            inputs.add(s);
        }
        return anyNonEmpty ? inputs : null;
    }

    /** 生成 {@code count} 个空向量（对应空文本批量短路）。 */
    static List<float[]> emptyVectors(int count) {
        List<float[]> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) out.add(new float[0]);
        return out;
    }

    /** 解析 OpenAI 兼容响应 {@code data[].embedding}（按 {@code data[].index} 排序，仅支持 float 数组）。 */
    static List<float[]> parseOpenAiData(String respBody, int expected) {
        Map<String, Object> json = Json.tryParseObject(respBody);
        List<Object> data = json == null ? null : Json.asList(json.get("data"));
        if (data == null || data.isEmpty()) {
            throw new IllegalStateException("Embedding 服务响应缺少 data 字段");
        }
        record Indexed(int index, float[] vector) {}
        List<Indexed> parsed = new ArrayList<>(data.size());
        for (int i = 0; i < data.size(); i++) {
            Map<String, Object> item = Json.asObject(data.get(i));
            if (item == null) continue;
            List<Object> nums = Json.asList(item.get("embedding"));
            if (nums == null) {
                throw new IllegalStateException("Embedding 服务返回了不支持的 embedding 格式（仅支持 float 数组）");
            }
            int index = item.get("index") instanceof Number n ? n.intValue() : i;
            parsed.add(new Indexed(index, toFloatArray(nums)));
        }
        parsed.sort(Comparator.comparingInt(Indexed::index));
        List<float[]> out = new ArrayList<>(parsed.size());
        for (Indexed p : parsed) out.add(p.vector());
        if (out.size() != expected) {
            throw new IllegalStateException(
                    "Embedding 服务返回向量数量不匹配：期望 " + expected + "，实际 " + out.size());
        }
        return out;
    }

    /** 解析 Ollama {@code /api/embed} 响应 {@code embeddings[][]}。 */
    static List<float[]> parseOllamaEmbeddings(String respBody, int expected) {
        Map<String, Object> json = Json.tryParseObject(respBody);
        List<Object> rows = json == null ? null : Json.asList(json.get("embeddings"));
        if (rows == null || rows.isEmpty()) {
            throw new IllegalStateException(
                    "Ollama Embedding 响应缺少 embeddings 字段（需要 Ollama 0.2.x+ 的 /api/embed）");
        }
        List<float[]> out = new ArrayList<>(rows.size());
        for (Object row : rows) {
            List<Object> nums = Json.asList(row);
            if (nums == null) {
                throw new IllegalStateException("Ollama Embedding 响应 embeddings 元素不是数字数组");
            }
            out.add(toFloatArray(nums));
        }
        if (out.size() != expected) {
            throw new IllegalStateException(
                    "Ollama Embedding 返回向量数量不匹配：期望 " + expected + "，实际 " + out.size());
        }
        return out;
    }

    private static float[] toFloatArray(List<Object> nums) {
        float[] v = new float[nums.size()];
        for (int j = 0; j < nums.size(); j++) {
            Object n = nums.get(j);
            v[j] = n instanceof Number num ? num.floatValue() : Float.NaN;
        }
        return v;
    }
}
