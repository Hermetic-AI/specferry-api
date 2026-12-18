package io.specferry.core.policy;

/**
 * 身份认证端口。签名来自 docs/04 §3。
 *
 * <p>开源实现：本地账号、邀请、停用，密码以 Argon2id 加摘要存储，登录限速并审计失败。
 */
public interface IdentityProvider {

    /** 本地身份的签发方标识。 */
    String LOCAL_ISSUER = "specferry:local";

    /**
     * 校验登录请求。
     *
     * @return 认证通过的身份
     * @throws io.specferry.core.policy.AuthenticationFailed 凭据无效或账号不可用时抛出，不区分「账号不存在」与「密码错误」
     */
    VerifiedIdentity authenticate(LoginContext context);
}
