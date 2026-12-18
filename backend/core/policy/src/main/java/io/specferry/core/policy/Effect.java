package io.specferry.core.policy;

/**
 * 授权结论的效应，也用于 {@code audit_event.decision}。只有 ALLOW 与 DENY，没有「继承」或「未知」。
 */
public enum Effect {
    ALLOW,
    DENY
}
