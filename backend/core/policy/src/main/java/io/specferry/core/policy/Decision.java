package io.specferry.core.policy;

import java.util.Objects;

/**
 * 授权结论。附带原因码，用于审计与界面提示（{@code audit_event.reason_code}）。
 *
 * @param effect     效应
 * @param reasonCode 原因码，如 {@code ROLE_GRANTED}、{@code RESOURCE_DENY_RULE}、{@code DEFAULT_DENY}
 */
public record Decision(Effect effect, String reasonCode) {

    /** 没有任何显式 ALLOW 时的默认结论：其余拒绝（docs/04 §2.2）。 */
    public static final String DEFAULT_DENY = "DEFAULT_DENY";

    public Decision {
        Objects.requireNonNull(effect, "effect must not be null");
        Objects.requireNonNull(reasonCode, "reasonCode must not be null");
    }

    public static Decision allow(String reasonCode) {
        return new Decision(Effect.ALLOW, reasonCode);
    }

    public static Decision deny(String reasonCode) {
        return new Decision(Effect.DENY, reasonCode);
    }

    public boolean isAllowed() {
        return effect == Effect.ALLOW;
    }
}
