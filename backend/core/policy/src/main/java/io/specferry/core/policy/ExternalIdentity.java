package io.specferry.core.policy;

import java.util.Objects;

/**
 * 第三方登录返回的外部身份（docs/25 §2）：在「找到或创建账号」之前就返回，不要求平台账号已存在，
 * 因此不能复用要求 {@code userId} 已存在的 {@link VerifiedIdentity}。
 *
 * <p>签发方固定为 {@code provider:<登录方式标识>}（docs/25 §3.4），按「登录方式 + 对方的账号标识」
 * 认人；不自动合并本地账号。显示名与邮箱用于资料同步，可为 null。
 *
 * @param issuer      平台侧身份签发方（{@code provider:<code>}）
 * @param subject     签发方内的稳定账号标识（来自对方的用户信息）
 * @param displayName 对方返回的显示名，可为 null
 * @param email       对方返回的邮箱，可为 null
 */
public record ExternalIdentity(String issuer, String subject, String displayName, String email) {

    public ExternalIdentity {
        Objects.requireNonNull(issuer, "issuer must not be null");
        Objects.requireNonNull(subject, "subject must not be null");
    }
}
