package io.github.lincanyitse.telafati.config;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 供应商动态参数视图：包装 {@code tela.fati.providers.<name>} 的松散 Map，提供分隔符归一化读取与类型转换。
 *
 * <p>键名归一化规则：忽略 {@code -}、{@code _}、{@code .} 与大小写，因此 {@code base-url}、{@code baseUrl}、 {@code
 * base_url} 等价。内层 Map 来自 YAML / 环境变量松散绑定时键名不会自动统一，必须经过本视图读取；冲突时后出现的原始键覆盖先出现的同名归一化键。
 * 本类零第三方依赖，线程安全（内部数据构造后不可变）。
 */
public final class ProviderSpec {

    private final String name;
    private final Map<String, Object> raw;
    private final Map<String, Object> normalized;

    /**
     * 创建供应商参数视图。
     *
     * @param name 供应商标识名（用于错误提示定位 {@code tela.fati.providers.<name>}）
     * @param properties 原始参数 Map（会被防御性拷贝）
     */
    public ProviderSpec(String name, Map<String, ?> properties) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        Map<String, Object> copy = new LinkedHashMap<>();
        Map<String, Object> norm = new LinkedHashMap<>();
        if (properties != null) {
            for (Map.Entry<String, ?> e : properties.entrySet()) {
                String key = String.valueOf(e.getKey());
                copy.put(key, e.getValue());
                norm.put(normalizeKey(key), e.getValue());
            }
        }
        this.raw = Collections.unmodifiableMap(copy);
        this.normalized = Collections.unmodifiableMap(norm);
    }

    /**
     * 归一化配置键名（去除 {@code -}、{@code _}、{@code .} 并转小写）。
     *
     * @param key 原始键名
     * @return 归一化后的键名
     */
    public static String normalizeKey(String key) {
        if (key == null) return "";
        StringBuilder sb = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '-' || c == '_' || c == '.') continue;
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * 在 provider 注册表 Map 中查找键名：先精确匹配，未命中再按插入顺序忽略大小写匹配一次（兼容环境变量大写键名）。
     *
     * @param providers 注册表 Map（键为注册名），可为 null
     * @param name 要查找的 provider 名
     * @return 实际命中的 Map 键名（保持原书写格式），未命中返回 null
     */
    public static String findKey(Map<String, ?> providers, String name) {
        if (providers == null || providers.isEmpty() || name == null || name.isBlank()) return null;
        if (providers.containsKey(name)) return name;
        for (String key : providers.keySet()) {
            if (key != null && key.equalsIgnoreCase(name)) return key;
        }
        return null;
    }

    /**
     * 在 {@code Map<String, Map<String, Object>>} 型 provider 注册表中按 {@link #findKey} 规则取出参数 Map。
     *
     * @param providers 注册表 Map
     * @param name 要查找的 provider 名
     * @return 命中的参数 Map，未命中返回 null
     */
    public static Map<String, Object> findEntry(
            Map<String, Map<String, Object>> providers, String name) {
        String key = findKey(providers, name);
        return key != null ? providers.get(key) : null;
    }

    /**
     * @return 供应商标识名
     */
    public String name() {
        return name;
    }

    /**
     * @return 不可变的原始键值视图（保留原始键名与书写格式，供未知键检查与错误提示使用）
     */
    public Map<String, Object> raw() {
        return raw;
    }

    /**
     * @return 原始键名集合（保持插入顺序）
     */
    public Set<String> rawKeys() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(raw.keySet()));
    }

    /**
     * 判断指定键是否存在（按归一化规则匹配）。
     *
     * @param key 配置键
     * @return 存在且值非 null 时返回 true
     */
    public boolean has(String key) {
        return get(key) != null;
    }

    /**
     * 按键读取原始值（按归一化规则匹配）。
     *
     * @param key 配置键
     * @return 原始值，不存在时为 null
     */
    public Object get(String key) {
        return normalized.get(normalizeKey(key));
    }

    /**
     * 读取字符串配置。
     *
     * @param key 配置键
     * @param defaultValue 缺省值
     * @return 字符串值（非字符串标量按 {@code toString} 转换），不存在时为 {@code defaultValue}
     */
    public String getString(String key, String defaultValue) {
        Object v = get(key);
        if (v == null) return defaultValue;
        return v instanceof String s ? s : String.valueOf(v);
    }

    /**
     * 读取字符串配置（缺省为 null）。
     *
     * @param key 配置键
     * @return 字符串值或 null
     */
    public String getString(String key) {
        return getString(key, null);
    }

    /**
     * 读取 int 配置（兼容 {@code Number} 与数字字符串）。
     *
     * @param key 配置键
     * @param defaultValue 缺省值（不存在或格式非法时返回）
     * @return int 值
     */
    public int getInt(String key, int defaultValue) {
        Object v = get(key);
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) {
            try {
                return Integer.parseInt(s.strip());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    /**
     * 读取 long 配置（兼容 {@code Number} 与数字字符串）。
     *
     * @param key 配置键
     * @param defaultValue 缺省值
     * @return long 值
     */
    public long getLong(String key, long defaultValue) {
        Object v = get(key);
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s) {
            try {
                return Long.parseLong(s.strip());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    /**
     * 读取浮点配置（兼容 {@code Number} 与数字字符串）。
     *
     * @param key 配置键
     * @param defaultValue 缺省值
     * @return double 值
     */
    public double getDouble(String key, double defaultValue) {
        Object v = get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) {
            try {
                return Double.parseDouble(s.strip());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    /**
     * 读取可选浮点配置：未设置或无法解析为数字时返回 null（用于区分“未配置”与显式配置的默认值）。
     *
     * @param key 配置键
     * @return 浮点值或 null
     */
    public Double getDoubleOrNull(String key) {
        Object v = get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) {
            try {
                return Double.parseDouble(s.strip());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * 读取布尔配置（兼容 {@code Boolean}、{@code "true"/"false"/"1"/"0"/"yes"/"no"} 与数字 0/1）。
     *
     * @param key 配置键
     * @param defaultValue 缺省值
     * @return boolean 值
     */
    public boolean getBoolean(String key, boolean defaultValue) {
        Object v = get(key);
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        if (v instanceof String s) {
            String t = s.strip().toLowerCase(Locale.ROOT);
            if (t.equals("true") || t.equals("1") || t.equals("yes")) return true;
            if (t.equals("false") || t.equals("0") || t.equals("no")) return false;
        }
        return defaultValue;
    }

    /**
     * 读取嵌套 Map 配置（如 {@code extra-body}、{@code extra-input}），返回可修改的浅拷贝。
     *
     * @param key 配置键
     * @return 键为字符串的可修改 Map 副本；不存在或不是 Map 时返回空的可修改 Map
     */
    public Map<String, Object> getMap(String key) {
        Object v = get(key);
        Map<String, Object> out = new LinkedHashMap<>();
        if (v instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        return out;
    }

    /**
     * 校验必填非空字符串参数，缺失时抛出带配置路径的中文异常。
     *
     * @param key 配置键
     * @param label 人类可读的参数中文说明
     * @return 去除首尾空白后的非空字符串
     * @throws IllegalArgumentException 参数缺失或为空白时
     */
    public String requireString(String key, String label) {
        String v = getString(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException(
                    "供应商 '"
                            + name
                            + "' 缺少必填参数 "
                            + label
                            + "（请设置 tela.fati.providers."
                            + name
                            + "."
                            + key
                            + "）");
        }
        return v.strip();
    }
}
