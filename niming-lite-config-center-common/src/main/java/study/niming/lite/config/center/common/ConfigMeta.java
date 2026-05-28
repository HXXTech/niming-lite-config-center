package study.niming.lite.config.center.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * 配置元数据模型。
 * <p>
 * Redis 中每个 Key 对应的 Value 均序列化为 JSON 的 {@code ConfigMeta} 对象，示例：
 * <pre>
 * {
 *   "value":     "jdbc:mysql://localhost:3306/db",
 *   "type":      "STRING",
 *   "desc":      "数据库连接地址",
 *   "encrypted": false,
 *   "version":   3,
 *   "updatedAt": 1714000000000,
 *   "updatedBy": "admin"
 * }
 * </pre>
 *
 * @author sanyecao
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ConfigMeta {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** JSON 对象起始字符 */
    private static final String JSON_OBJECT_PREFIX = "{";

    /** 配置值（明文或密文） */
    private String value;
    /** 数据类型，默认 STRING */
    private DataType type = DataType.STRING;
    /** 配置说明 */
    private String desc;
    /** 是否加密，{@code true} 时 value 为密文 */
    private boolean encrypted = false;
    /** 乐观版本号，每次写入自增 */
    private long version = 1L;
    /** 最后更新时间戳（毫秒） */
    private long updatedAt;
    /** 最后更新人 */
    private String updatedBy = "admin";

    public ConfigMeta() {
    }

    /** 快速构造：仅指定 value，其余字段使用默认值。 */
    public ConfigMeta(String value) {
        this.value = value;
        this.updatedAt = System.currentTimeMillis();
    }

    /** 完整构造。 */
    public ConfigMeta(String value, DataType type, String desc, boolean encrypted) {
        this.value = value;
        this.type = type != null ? type : DataType.STRING;
        this.desc = desc;
        this.encrypted = encrypted;
        this.updatedAt = System.currentTimeMillis();
    }

    // ── 序列化 / 反序列化 ─────────────────────────────────────────────────────

    /**
     * 序列化为 JSON 字符串，用于写入 Redis。
     *
     * @throws RuntimeException 序列化失败时抛出
     */
    public String toJson() {
        try {
            return MAPPER.writeValueAsString(this);
        } catch (IOException e) {
            throw new RuntimeException("ConfigMeta 序列化失败", e);
        }
    }

    /**
     * 从 Redis 读取的 JSON 字符串反序列化为 {@link ConfigMeta}。
     * <p>
     * 兼容旧版裸字符串：非 JSON 格式时直接作为 value 包装返回。
     *
     * @param json Redis 中存储的字符串，为 null 时返回 null
     * @throws RuntimeException JSON 解析失败时抛出
     */
    public static ConfigMeta parse(String json) {
        if (json == null) {
            return null;
        }
        if (json.trim().isEmpty()) {
            return new ConfigMeta("");
        }
        if (!json.trim().startsWith(JSON_OBJECT_PREFIX)) {
            return new ConfigMeta(json);
        }
        try {
            return MAPPER.readValue(json, ConfigMeta.class);
        } catch (IOException e) {
            throw new RuntimeException("ConfigMeta 反序列化失败: " + e.getMessage(), e);
        }
    }

    // ── 类型校验 ──────────────────────────────────────────────────────────────

    /**
     * 校验 {@link #value} 是否符合 {@link #type} 的格式要求。
     * 加密配置（{@code encrypted=true}）跳过校验，直接返回 {@code true}。
     */
    public boolean isValueValid() {
        if (encrypted || type == null) {
            return true;
        }
        return type.isValid(value);
    }

    /**
     * 写入前校验，不合法时抛出 {@link IllegalArgumentException}。
     */
    public void validateOrThrow() {
        if (!isValueValid()) {
            throw new IllegalArgumentException(
                    String.format("配置值 [%s] 与声明类型 [%s] 不匹配，写入被拒绝", value, type));
        }
    }

    // ── 版本自增 ──────────────────────────────────────────────────────────────

    /**
     * 基于旧版本递增版本号并更新时间戳。
     *
     * @param oldMeta 旧版本，首次写入时传 null（版本从 1 开始）
     */
    public ConfigMeta withNextVersion(ConfigMeta oldMeta) {
        this.version = (oldMeta != null ? oldMeta.version : 0L) + 1L;
        this.updatedAt = System.currentTimeMillis();
        return this;
    }

    // ── Getter / Setter ───────────────────────────────────────────────────────

    public String getValue() { return value; }
    public void setValue(String value) { this.value = value; }

    public DataType getType() { return type; }
    public void setType(DataType type) { this.type = type; }

    public String getDesc() { return desc; }
    public void setDesc(String desc) { this.desc = desc; }

    public boolean isEncrypted() { return encrypted; }
    public void setEncrypted(boolean encrypted) { this.encrypted = encrypted; }

    public long getVersion() { return version; }
    public void setVersion(long version) { this.version = version; }

    public long getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(long updatedAt) { this.updatedAt = updatedAt; }

    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }

    @Override
    public String toString() {
        return "ConfigMeta{" +
                "value='" + (encrypted ? "***" : value) + '\'' +
                ", type=" + type +
                ", desc='" + desc + '\'' +
                ", encrypted=" + encrypted +
                ", version=" + version +
                ", updatedAt=" + updatedAt +
                ", updatedBy='" + updatedBy + '\'' +
                '}';
    }
}
