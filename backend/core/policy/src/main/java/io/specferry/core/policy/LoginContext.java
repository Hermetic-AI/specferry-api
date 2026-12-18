package io.specferry.core.policy;

import java.util.Arrays;
import java.util.Objects;

/**
 * 登录请求。凭据只保留在内存，不进入日志：{@link #toString()} 不含凭据，用完请调用 {@link #destroy()} 抹除。
 *
 * @param issuer     身份签发方，本地账号为 {@link IdentityProvider#LOCAL_ISSUER}
 * @param subject    登录名，对应 {@code identity(issuer, subject)}
 * @param credential 密码或其他证明材料
 */
public record LoginContext(String issuer, String subject, char[] credential) {

    public LoginContext {
        Objects.requireNonNull(issuer, "issuer must not be null");
        Objects.requireNonNull(subject, "subject must not be null");
        credential = credential == null ? new char[0] : credential.clone();
    }

    @Override
    public char[] credential() {
        return credential.clone();
    }

    /** 抹除内存中的凭据。 */
    public void destroy() {
        Arrays.fill(credential, '\0');
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof LoginContext other
                && issuer.equals(other.issuer) && subject.equals(other.subject)
                && Arrays.equals(credential, other.credential);
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(issuer, subject) + Arrays.hashCode(credential);
    }

    @Override
    public String toString() {
        return "LoginContext[issuer=" + issuer + ", subject=" + subject + ", credential=****]";
    }
}
