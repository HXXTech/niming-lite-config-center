package niming.lite.config.center.common.model;

/**
 * 单个 CEK 版本条目。
 * <p>
 * JSON: {@code {"version": 1, "cipherText": "v1:Base64(IV):Base64(...)"}}
 *
 * @author sanyecao
 */
public class CekEntry {

    private Integer version;
    private String cipherText;

    public CekEntry() {
    }

    public CekEntry(Integer version, String cipherText) {
        this.version = version;
        this.cipherText = cipherText;
    }

    public Integer getVersion() {
        return version;
    }

    public void setVersion(Integer version) {
        this.version = version;
    }

    public String getCipherText() {
        return cipherText;
    }

    public void setCipherText(String cipherText) {
        this.cipherText = cipherText;
    }
}
