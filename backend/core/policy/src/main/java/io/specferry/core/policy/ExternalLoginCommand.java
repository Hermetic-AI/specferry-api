package io.specferry.core.policy;

import java.util.Arrays;
import java.util.Objects;

/**
 * 第三方登录的校验请求（docs/25 §4.2）。
 *
 * <p>凭据只保留在内存，不进入日志：{@link #toString()} 不含凭据，用完请调用 {@link #destroy()} 抹除。
 *
 * <p>自定义登录接口类型携带 {@code username}/{@code credential}；OpenID Connect 回调携带
 * {@code authorizationCode}（其余字段为 null）。连接器按类型取用所需字段。
 *
 * @param providerCode      登录方式标识（路径里的 {@code code}）
 * @param username          用户在对方系统输入的账号，OIDC 流程为 null
 * @param credential        用户在对方系统输入的密码，OIDC 流程为 null
 * @param authorizationCode OIDC 回调换到的一次性授权码，自定义登录接口流程为 null
 */
public record ExternalLoginCommand(String providerCode, String username, char[] credential,
        String authorizationCode) {

    public ExternalLoginCommand {
        Objects.requireNonNull(providerCode, "providerCode must not be null");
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
    public String toString() {
        return "ExternalLoginCommand[providerCode=" + providerCode + ", username=" + username
                + ", credential=****, authorizationCode=" + (authorizationCode == null ? "null" : "****") + "]";
    }
}
