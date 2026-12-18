package io.specferry.core.policy;

/**
 * 认证失败。对外只呈现统一的「凭据无效」，具体原因写入审计。
 */
public class AuthenticationFailed extends RuntimeException {

    public AuthenticationFailed(String reasonCode) {
        super(reasonCode);
    }

    public AuthenticationFailed(String reasonCode, Throwable cause) {
        super(reasonCode, cause);
    }

    /** 供审计记录的原因码。 */
    public String reasonCode() {
        return getMessage();
    }
}
