package io.specferry.core.policy;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 运行授权。平台鉴权 {@code request.run} 与 {@code environment.use} 后签发 60 秒一次性票据，
 * Agent 校验签名、期限、重放与本地授权交集（docs/02 §1.2）。
 *
 * <p>本类型是票据中已验签的声明，不含签名本身。
 *
 * @param jti                 票据唯一 ID，用于防重放
 * @param issuer              签发方
 * @param audience            接收方（站点或设备）
 * @param subjectId           发起用户
 * @param projectId           项目
 * @param environmentId       环境
 * @param deviceId            执行设备
 * @param origin              发起页面 origin
 * @param nonce               本机挑战随机数
 * @param templateDigest      请求模板摘要
 * @param authorizationVersion 授权版本，撤权后旧票据失效
 * @param expiresAt           过期时间
 */
public record ExecutionGrant(
        UUID jti,
        String issuer,
        String audience,
        ObjectId subjectId,
        ObjectId projectId,
        ObjectId environmentId,
        ObjectId deviceId,
        String origin,
        String nonce,
        Sha256Digest templateDigest,
        long authorizationVersion,
        Instant expiresAt) {

    public ExecutionGrant {
        Objects.requireNonNull(jti, "jti must not be null");
        Objects.requireNonNull(issuer, "issuer must not be null");
        Objects.requireNonNull(audience, "audience must not be null");
        Objects.requireNonNull(subjectId, "subjectId must not be null");
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(environmentId, "environmentId must not be null");
        Objects.requireNonNull(deviceId, "deviceId must not be null");
        Objects.requireNonNull(origin, "origin must not be null");
        Objects.requireNonNull(nonce, "nonce must not be null");
        Objects.requireNonNull(templateDigest, "templateDigest must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
    }

    public boolean isExpired(Instant now) {
        return !expiresAt.isAfter(now);
    }
}
