package niming.lite.config.center.common.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * 单个 env 的注册信息 — 零 Map，全强类型。
 * <p>
 * JSON：
 * <pre>{@code
 * {
 *   "assignedDb": 5,
 *   "status":     "active",
 *   "createdAt":  "2025-07-02T00:00:00Z",
 *   "remark":     "",
 *   "ceks": [
 *     { "version": 1, "cipherText": "v1:..." },
 *     { "version": 3, "cipherText": "v1:..." }
 *   ]
 * }
 * }</pre>
 *
 * @author sanyecao
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EnvInfo {

    private Integer assignedDb;
    private String status = "active";
    private String createdAt;
    private String remark = "";
    private List<CekEntry> ceks = new ArrayList<>(4);

    public EnvInfo() {
    }

    public EnvInfo(Integer assignedDb, String status, String createdAt, String remark) {
        this.assignedDb = assignedDb;
        this.status = status;
        this.createdAt = createdAt;
        this.remark = remark;
    }

    public Integer getAssignedDb() {
        return assignedDb;
    }

    public void setAssignedDb(Integer assignedDb) {
        this.assignedDb = assignedDb;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public List<CekEntry> getCeks() {
        return ceks;
    }

    public void setCeks(List<CekEntry> ceks) {
        this.ceks = ceks != null ? new ArrayList<>(ceks) : new ArrayList<>(4);
    }

    /**
     * 按版本号获取 CEK 密文。
     *
     * @param version CEK 版本号
     * @return CEK 密文，不存在返回 null
     */
    public String getCek(int version) {
        for (CekEntry cekEntry : ceks) {
            if (cekEntry.getVersion() != null && cekEntry.getVersion() == version) {
                return cekEntry.getCipherText();
            }
        }
        return null;
    }

    /**
     * 写入或覆盖指定版本的 CEK 密文。
     *
     * @param version    CEK 版本号
     * @param cipherText RootKey 加密后的 CEK 密文
     */
    public void putCek(int version, String cipherText) {
        for (CekEntry cekEntry : ceks) {
            if (cekEntry.getVersion() != null && cekEntry.getVersion() == version) {
                cekEntry.setCipherText(cipherText);
                return;
            }
        }
        ceks.add(new CekEntry(version, cipherText));
    }

    /**
     * 获取最大 CEK 版本号。
     *
     * @return 最大版本号，不存在时返回 0
     */
    public int maxCekVersion() {
        return ceks.stream().mapToInt(CekEntry::getVersion).max().orElse(0);
    }

    /**
     * 判断指定版本的 CEK 是否存在。
     *
     * @param version CEK 版本号
     * @return true 表示存在
     */
    public boolean hasCek(int version) {
        return ceks.stream().anyMatch(c -> c.getVersion() != null && c.getVersion() == version);
    }
}
