package io.github.lincanyitse.telafati.json;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 零依赖极简 JSON 解析与序列化工具（造轮子，不引入 Jackson/Gson 到 core/llm 依赖链）。 支持标准 RFC 8259
 * 子集：对象(LinkedHashMap)、数组(List)、字符串(含 Unicode 十六进制转义)、数字(Long/Double)、布尔、null。
 */
public final class Json {

    private Json() {}

    /**
     * 解析 JSON 文本为 Java 对象。
     *
     * @param text JSON 文本，不能为空
     * @return 解析结果：对象为 {@code Map<String, Object>}，数组为 {@code List<Object>}，数字为 Long / Double
     * @throws IllegalArgumentException 文本为空、非法 JSON 或存在尾随字符时抛出
     */
    public static Object parse(String text) {
        if (text == null) throw new IllegalArgumentException("JSON text must not be null");
        Parser p = new Parser(text);
        p.skipWhitespace();
        Object value = p.parseValue();
        p.skipWhitespace();
        if (p.pos < p.length) throw p.error("trailing characters after JSON value");
        return value;
    }

    /**
     * 解析 JSON 文本，要求根节点为对象。
     *
     * @param text JSON 文本
     * @return 根对象的 Map 视图
     * @throws IllegalArgumentException 非法 JSON 或根节点不是对象时抛出
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object value = parse(text);
        if (!(value instanceof Map))
            throw new IllegalArgumentException("expected JSON object at root");
        return (Map<String, Object>) value;
    }

    /**
     * 容错解析：任何解析失败（非法 JSON、根节点非对象）都返回 null 而不抛异常。
     *
     * @param text JSON 文本
     * @return 根对象的 Map 视图；解析失败返回 null
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> tryParseObject(String text) {
        try {
            Object value = parse(text);
            return value instanceof Map ? (Map<String, Object>) value : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 序列化为 JSON 文本。支持 null、字符串、Boolean / Byte / Short / Integer / Long、 Float / Double（NaN 与无穷序列化为
     * null）、其他 Number（按 {@code toString}）、 {@code Map}（键转字符串）、{@code Iterable}、任意数组；其他类型按 {@code
     * toString} 作为字符串输出。
     *
     * @param value 待序列化的值
     * @return JSON 文本
     */
    public static String stringify(Object value) {
        StringBuilder sb = new StringBuilder(64);
        writeValue(sb, value);
        return sb.toString();
    }

    // ---------- 便捷读取 ----------

    /**
     * 若值为对象则转型返回，否则返回 null。
     *
     * @param v 解析出的 JSON 值
     * @return {@code Map<String, Object>}，或 null
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object v) {
        return v instanceof Map ? (Map<String, Object>) v : null;
    }

    /**
     * 若值为数组则转型返回，否则返回 null。
     *
     * @param v 解析出的 JSON 值
     * @return {@code List<Object>}，或 null
     */
    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object v) {
        return v instanceof List ? (List<Object>) v : null;
    }

    /**
     * 按路径逐级读取：对象按键取值，数组按索引取值（键需为数字）。 任一级不匹配或索引越界即返回 null，不抛异常。
     *
     * @param root 解析出的 JSON 值（通常为 Map 或 List）
     * @param path 路径段：对象键名或数组索引的字符串形式
     * @return 路径终点的值；路径不存在返回 null
     */
    public static Object at(Object root, String... path) {
        Object cur = root;
        for (String key : path) {
            if (cur instanceof Map<?, ?> map) {
                cur = map.get(key);
            } else if (cur instanceof List<?> list) {
                try {
                    int idx = Integer.parseInt(key);
                    cur = (idx >= 0 && idx < list.size()) ? list.get(idx) : null;
                } catch (NumberFormatException e) {
                    return null;
                }
            } else {
                return null;
            }
        }
        return cur;
    }

    /**
     * 若为字符串则返回该值，否则返回默认值。
     *
     * @param v 解析出的 JSON 值
     * @param fallback 默认值（v 不是字符串时返回）
     * @return 字符串值或 fallback
     */
    public static String str(Object v, String fallback) {
        return v instanceof String s ? s : fallback;
    }

    /**
     * 按路径读取字符串：路径不存在或终点不是字符串时返回默认值。
     *
     * @param root 解析出的 JSON 值
     * @param fallback 默认值
     * @param path 路径段（见 {@link #at}）
     * @return 路径终点的字符串值或 fallback
     */
    public static String strAt(Object root, String fallback, String... path) {
        return str(at(root, path), fallback);
    }

    /**
     * 若为数字则返回其 int 值，否则返回默认值。
     *
     * @param v 解析出的 JSON 值
     * @param fallback 默认值（v 不是数字时返回）
     * @return int 值或 fallback
     */
    public static int intVal(Object v, int fallback) {
        return v instanceof Number n ? n.intValue() : fallback;
    }

    /**
     * 按路径读取 int：路径不存在或终点不是数字时返回默认值。
     *
     * @param root 解析出的 JSON 值
     * @param fallback 默认值
     * @param path 路径段（见 {@link #at}）
     * @return 路径终点的 int 值或 fallback
     */
    public static int intAt(Object root, int fallback, String... path) {
        return intVal(at(root, path), fallback);
    }

    /**
     * 若为布尔值则返回该值，否则返回默认值。
     *
     * @param v 解析出的 JSON 值
     * @param fallback 默认值（v 不是布尔值时返回）
     * @return 布尔值或 fallback
     */
    public static boolean boolVal(Object v, boolean fallback) {
        return v instanceof Boolean b ? b : fallback;
    }

    // ---------- Serializer ----------

    private static void writeValue(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            writeString(sb, s);
        } else if (value instanceof Boolean
                || value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long) {
            sb.append(value);
        } else if (value instanceof Float f) {
            if (f.isNaN() || f.isInfinite()) sb.append("null");
            else sb.append(f);
        } else if (value instanceof Double d) {
            if (d.isNaN() || d.isInfinite()) sb.append("null");
            else sb.append(d);
        } else if (value instanceof Number n) {
            sb.append(n.toString());
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeString(sb, String.valueOf(e.getKey()));
                sb.append(':');
                writeValue(sb, e.getValue());
            }
            sb.append('}');
        } else if (value instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object item : it) {
                if (!first) sb.append(',');
                first = false;
                writeValue(sb, item);
            }
            sb.append(']');
        } else if (value.getClass().isArray()) {
            sb.append('[');
            int len = Array.getLength(value);
            for (int i = 0; i < len; i++) {
                if (i > 0) sb.append(',');
                writeValue(sb, Array.get(value, i));
            }
            sb.append(']');
        } else {
            writeString(sb, value.toString());
        }
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append("\\u00");
                        sb.append(Character.forDigit((c >> 4) & 0xF, 16));
                        sb.append(Character.forDigit(c & 0xF, 16));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ---------- Parser ----------

    private static final class Parser {
        private final String s;
        private final int length;
        private int pos;

        Parser(String s) {
            this.s = s;
            this.length = s.length();
        }

        IllegalArgumentException error(String msg) {
            return new IllegalArgumentException(msg + " at position " + pos);
        }

        void skipWhitespace() {
            while (pos < length) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        Object parseValue() {
            if (pos >= length) throw error("unexpected end of JSON");
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> parseObjectValue();
                case '[' -> parseArrayValue();
                case '"' -> parseString();
                case 't' -> {
                    expect("true");
                    yield Boolean.TRUE;
                }
                case 'f' -> {
                    expect("false");
                    yield Boolean.FALSE;
                }
                case 'n' -> {
                    expect("null");
                    yield null;
                }
                default -> parseNumber();
            };
        }

        private void expect(String word) {
            if (!s.startsWith(word, pos)) throw error("expected '" + word + "'");
            pos += word.length();
        }

        private Map<String, Object> parseObjectValue() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (pos < length && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            for (; ; ) {
                skipWhitespace();
                if (pos >= length || s.charAt(pos) != '"')
                    throw error("expected object key string");
                String key = parseString();
                skipWhitespace();
                if (pos >= length || s.charAt(pos) != ':') throw error("expected ':'");
                pos++;
                skipWhitespace();
                Object value = parseValue();
                map.put(key, value);
                skipWhitespace();
                if (pos >= length) throw error("unterminated object");
                char c = s.charAt(pos++);
                if (c == '}') return map;
                if (c != ',') throw error("expected ',' or '}'");
            }
        }

        private List<Object> parseArrayValue() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (pos < length && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            for (; ; ) {
                skipWhitespace();
                list.add(parseValue());
                skipWhitespace();
                if (pos >= length) throw error("unterminated array");
                char c = s.charAt(pos++);
                if (c == ']') return list;
                if (c != ',') throw error("expected ',' or ']'");
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder(16);
            while (pos < length) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= length) throw error("unterminated escape");
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > length) throw error("incomplete unicode escape");
                            int code = 0;
                            for (int i = 0; i < 4; i++) {
                                int hex = Character.digit(s.charAt(pos++), 16);
                                if (hex < 0) throw error("invalid hex in unicode escape");
                                code = (code << 4) | hex;
                            }
                            sb.append((char) code);
                        }
                        default -> throw error("invalid escape '\\" + esc + "'");
                    }
                } else {
                    if (c < 0x20) throw error("unescaped control character in string");
                    sb.append(c);
                }
            }
            throw error("unterminated string");
        }

        private Object parseNumber() {
            int start = pos;
            if (pos < length && s.charAt(pos) == '-') pos++;
            if (pos >= length || !Character.isDigit(s.charAt(pos)))
                throw error("invalid JSON value");
            if (s.charAt(pos) == '0') {
                pos++;
            } else {
                while (pos < length && Character.isDigit(s.charAt(pos))) pos++;
            }
            boolean isDouble = false;
            if (pos < length && s.charAt(pos) == '.') {
                isDouble = true;
                pos++;
                if (pos >= length || !Character.isDigit(s.charAt(pos)))
                    throw error("expected digit after decimal point");
                while (pos < length && Character.isDigit(s.charAt(pos))) pos++;
            }
            if (pos < length && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isDouble = true;
                pos++;
                if (pos < length && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                if (pos >= length || !Character.isDigit(s.charAt(pos)))
                    throw error("expected digit in exponent");
                while (pos < length && Character.isDigit(s.charAt(pos))) pos++;
            }
            String num = s.substring(start, pos);
            try {
                if (isDouble) return Double.parseDouble(num);
                return Long.parseLong(num);
            } catch (NumberFormatException e) {
                try {
                    return Double.parseDouble(num);
                } catch (NumberFormatException e2) {
                    throw error("invalid number '" + num + "'");
                }
            }
        }
    }
}
