package study.niming.lite.config.center.common;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 配置值的数据类型枚举。
 * <p>
 * 用于 {@link ConfigMeta#getType()} 字段，标识配置值的语义类型。
 * 写入时会对值进行类型合法性校验，不匹配则拒绝写入。
 *
 * <ul>
 *   <li>{@link #STRING}  — 任意字符串，不做额外校验</li>
 *   <li>{@link #INTEGER} — 32 位整数，校验 {@code Integer.parseInt}</li>
 *   <li>{@link #LONG}    — 64 位整数，校验 {@code Long.parseLong}</li>
 *   <li>{@link #BOOLEAN} — 布尔值，仅接受 {@code true/false}（忽略大小写）</li>
 *   <li>{@link #DOUBLE}  — 双精度浮点，校验 {@code Double.parseDouble}</li>
 *   <li>{@link #FLOAT}   — 单精度浮点，校验 {@code Float.parseFloat}</li>
 *   <li>{@link #JSON}    — JSON 对象或数组，校验是否为合法 JSON</li>
 * </ul>
 */
public enum DataType {

    /** 任意字符串（默认类型） */
    STRING,

    /** 32 位整数 */
    INTEGER,

    /** 64 位整数 */
    LONG,

    /** 布尔值（true / false） */
    BOOLEAN,

    /** 双精度浮点数 */
    DOUBLE,

    /** 单精度浮点数 */
    FLOAT,

    /** JSON 对象或数组 */
    JSON;

    /** 用于 JSON 合法性校验的共享 ObjectMapper（线程安全） */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 校验给定字符串是否符合本类型的格式要求。
     * <p>
     * 加密配置（{@code encrypted=true}）的值为密文，跳过类型校验。
     *
     * @param value 待校验的字符串值（明文）
     * @return {@code true} 表示合法，{@code false} 表示不合法
     */
    public boolean isValid(String value) {
        if (value == null) {
            return false;
        }
        switch (this) {
            case STRING:
                return true;
            case INTEGER:
                try {
                    Integer.parseInt(value.trim());
                    return true;
                } catch (NumberFormatException e) {
                    return false;
                }
            case LONG:
                try {
                    Long.parseLong(value.trim());
                    return true;
                } catch (NumberFormatException e) {
                    return false;
                }
            case BOOLEAN:
                String lower = value.trim().toLowerCase();
                return "true".equals(lower) || "false".equals(lower);
            case DOUBLE:
                try {
                    Double.parseDouble(value.trim());
                    return true;
                } catch (NumberFormatException e) {
                    return false;
                }
            case FLOAT:
                try {
                    Float.parseFloat(value.trim());
                    return true;
                } catch (NumberFormatException e) {
                    return false;
                }
            case JSON:
                return isValidJson(value.trim());
            default:
                return true;
        }
    }

    /**
     * 严格 JSON 合法性校验：通过 Jackson 实际解析，确保内容是合法的 JSON 对象或数组。
     * <p>
     * 能拦截中文逗号、缺少引号、非法字符等各类格式错误。
     */
    private static boolean isValidJson(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        String trimmed = value.trim();
        // 快速前置检查：必须以 { 或 [ 开头
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return false;
        }
        try {
            MAPPER.readTree(trimmed);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
