package io.specferry.core.policy;

import io.specferry.core.model.ObjectId;

import java.util.Objects;

/**
 * 认证通过的身份。公司发行版按 issuer 与 subject 绑定账号，不把邮箱当身份（docs/00 §4）。
 *
 * @param userId  平台用户 ID
 * @param issuer  身份签发方
 * @param subject 签发方内的稳定主体标识
 */
public record VerifiedIdentity(ObjectId userId, String issuer, String subject) {

    public VerifiedIdentity {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(issuer, "issuer must not be null");
        Objects.requireNonNull(subject, "subject must not be null");
    }
}
