package io.specferry.core.policy;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ActionTest {

    @Test
    void codesAreUniqueAndMatchControlledList() {
        // docs/04 §2.1 的项目权限码 + docs/24 §2 的空间权限码
        Set<String> expected = Set.of(
                "contract.read", "contract.write", "manual.write", "test.write", "request.run",
                "environment.use", "environment.manage", "secret.use", "secret.rotate",
                "project.export", "project.sync", "proposal.create", "proposal.approve",
                "docs.publish", "docs.share", "member.manage", "audit.read", "production.run",
                "workspace.member.manage", "workspace.role.manage", "workspace.update", "project.create");

        Set<String> codes = new HashSet<>();
        for (Action action : Action.values()) {
            assertThat(codes.add(action.code())).as("权限码重复: %s", action.code()).isTrue();
        }

        assertThat(codes).isEqualTo(expected);
        assertThat(Action.fromCode("production.run")).isEqualTo(Action.PRODUCTION_RUN);
        assertThat(Action.fromCode("workspace.member.manage")).isEqualTo(Action.WORKSPACE_MEMBER_MANAGE);
        assertThatThrownBy(() -> Action.fromCode("admin")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void tiersSplitProjectAndSpacePermissions() {
        // docs/24 §2：三层分开。空间权限只有 4 项，其余全是项目权限；每项都要有中文名与分组
        assertThat(Action.ofTier(Action.Tier.SPACE)).hasSize(4);
        assertThat(Action.ofTier(Action.Tier.PROJECT)).hasSize(18);
        for (Action action : Action.values()) {
            assertThat(action.label()).as("权限中文名: %s", action.code()).isNotBlank();
            assertThat(action.group()).as("权限分组: %s", action.code()).isNotBlank();
        }
        assertThat(Action.WORKSPACE_MEMBER_MANAGE.tier()).isEqualTo(Action.Tier.SPACE);
        assertThat(Action.CONTRACT_READ.tier()).isEqualTo(Action.Tier.PROJECT);
        assertThat(Arrays.stream(Action.values()).allMatch(a -> !a.label().isBlank())).isTrue();
    }
}
