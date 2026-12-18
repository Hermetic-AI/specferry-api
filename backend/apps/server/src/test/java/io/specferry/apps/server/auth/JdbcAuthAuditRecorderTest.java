package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 未知用户名占位主体派生规则：确定性、合法 UUID v4（version/variant 位正确）、不暴露原用户名。
 */
class JdbcAuthAuditRecorderTest {

    @Test
    void placeholderActorIdIsDeterministicUuidV4() {
        ObjectId first = JdbcAuthAuditRecorder.placeholderActorId("ghost-user");
        ObjectId second = JdbcAuthAuditRecorder.placeholderActorId("ghost-user");
        ObjectId other = JdbcAuthAuditRecorder.placeholderActorId("other-user");

        assertThat(first).isEqualTo(second);
        assertThat(other).isNotEqualTo(first);
        assertThat(first.value()).matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
        assertThat(first.toUuid().version()).isEqualTo(4);
        assertThat(first.toUuid().variant()).isEqualTo(2);
        // 占位主体不包含原用户名
        assertThat(first.value()).doesNotContain("ghost");
    }

    @Test
    void placeholderActorIdIsNullForMissingSubject() {
        assertThat(JdbcAuthAuditRecorder.placeholderActorId(null)).isNull();
        assertThat(JdbcAuthAuditRecorder.placeholderActorId("")).isNull();
    }
}
