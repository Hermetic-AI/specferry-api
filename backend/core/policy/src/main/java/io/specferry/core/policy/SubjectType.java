package io.specferry.core.policy;

import io.specferry.core.model.ObjectId;

import java.util.Objects;

/**
 * 主体类型与编码，对应 {@code role_binding.subject_type} 与 {@code audit_event.actor_type}（docs/04 §2）。
 */
public enum SubjectType {
    USER,
    GROUP,
    SERVICE_ACCOUNT,
    SYSTEM;

    /** 与存储一致的编码。 */
    public String code() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
