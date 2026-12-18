package io.specferry.core.policy;

import io.specferry.core.model.ObjectId;

import java.util.Objects;

/**
 * 被授权的主体：用户、组或服务账号。
 *
 * @param type 主体类型
 * @param id   主体 ID
 */
public record PrincipalRef(SubjectType type, ObjectId id) {

    public PrincipalRef {
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(id, "id must not be null");
    }

    public static PrincipalRef user(ObjectId id) {
        return new PrincipalRef(SubjectType.USER, id);
    }

    public static PrincipalRef group(ObjectId id) {
        return new PrincipalRef(SubjectType.GROUP, id);
    }

    public static PrincipalRef serviceAccount(ObjectId id) {
        return new PrincipalRef(SubjectType.SERVICE_ACCOUNT, id);
    }
}
