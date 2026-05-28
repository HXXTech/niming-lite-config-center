package study.niming.lite.config.center.common;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 配置值的数据类型枚举。
 * <p>
 * 用于 {@link ConfigMeta#getType()} 字段，标识配置值的语义类型。
 * 写入时会对值进行类型合法性校验，不匹配则拒绝写入。
 *
 * @author sanyecao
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

    /** JSON 对象起始字符 */
    private static final String JSON_OBJ_PREFIX = "{";
    /** JSON 数组起始字符 */
    private static final String JSON_ARR_PREFIX = "[";
    /** 布尔值 "true" 字符串 */
    private static final String BOOL_TRUE = "true";
    /** 布尔值 "false" 字符串 */
    private static final String BOOL_FALSE = "false";

    /**
     * 校验给定字符串是否符合本类型的格式要求。
     *
     * @param value 待校验的字符串值（明文）
     * @return {@code true} 表示合法
     */
    public boolean isValid(String value) {
        if (value == null) {
            return false;
        }
        switch (this) {
            case STRING:  return true;
            case INTEGER: try { Integer.parseInt(value.trim()); return true; } catch (NumberFormatException e) { return false; }
            case LONG:    try { Long.parseLong(value.trim());    return true; } catch (NumberFormatException e) { return false; }
            case BOOLEAN: { String l = value.trim().toLowerCase(); return BOOL_TRUE.equals(l) || BOOL_FALSE.equals(l); }
            case DOUBLE:  try { Double.parseDouble(value.trim()); return true; } catch (NumberFormatException e) { return false; }
            case FLOAT:   try { Float.parseFloat(value.trim());   return true; } catch (NumberFormatException e) { return false; }
            case JSON:    return isValidJson(value.trim());
            default:      return true;
        }
    }

    /**
     * 通过 Jackson 实际解析校验 JSON 合法性，确保内容是合法的 JSON 对象或数组。
     */
    private static boolean isValidJson(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        if (!value.startsWith(JSON_OBJ_PREFIX) && !value.startsWith(JSON_ARR_PREFIX)) {
            return false;
        }
        try {
            MAPPER.readTree(value);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
