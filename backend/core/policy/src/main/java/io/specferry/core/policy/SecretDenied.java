package io.specferry.core.policy;

/**
 * 密钥访问被拒绝。对外只给出原因码，不区分「密钥不存在」与「无权使用」。
 */
public class SecretDenied extends RuntimeException {

    public SecretDenied(String reasonCode) {
        super(reasonCode);
    }

    /** 供审计记录的原因码。 */
    public String reasonCode() {
        return getMessage();
    }
}
