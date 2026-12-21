package io.specferry.core.policy;

/**
 * 第三方登录连接器端口（docs/25 §4.2）：校验登录请求并返回外部身份，不要求平台账号已存在。
 *
 * <p>与 {@link IdentityProvider} 的区别：{@code IdentityProvider} 按 {@code identity(issuer, subject)}
 * 认证已有账号（要求 {@code userId} 已存在）；第三方账号第一次登录时人还没有，需要本端口先返回
 * 外部身份，再由服务层「找到或创建账号」。
 *
 * <p>开源实现：自定义登录接口（HTTP）与 OpenID Connect 两种。失败对外统一「登录失败」，具体原因
 * 经 {@code AuthenticationFailed} 的原因码写入审计（对方拒绝 AUTH_EXTERNAL_REJECTED、
 * 对方不可用/超时/格式错 EXTERNAL_UNAVAILABLE）。
 */
public interface IdentityConnector {

    /**
     * 校验登录请求。
     *
     * @return 对方返回的外部身份（签发方固定 {@code provider:<code>}）
     * @throws io.specferry.core.policy.AuthenticationFailed 校验失败时抛出，原因码区分
     *         {@code AUTH_EXTERNAL_REJECTED}（对方明确拒绝）与
     *         {@code EXTERNAL_UNAVAILABLE}（对方不可用、超时或返回不符合配置）
     */
    ExternalIdentity verify(ExternalLoginCommand command);
}
