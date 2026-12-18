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
        // docs/04 §2.1 推荐的权限码
        Set<String> expected = Set.of(
                "contract.read", "contract.write", "manual.write", "test.write", "request.run",
                "environment.use", "environment.manage", "secret.use", "secret.rotate",
                "project.export", "project.sync", "proposal.create", "proposal.approve",
                "docs.publish", "docs.share", "member.manage", "audit.read", "production.run");

        Set<String> codes = new HashSet<>();
        for (Action action : Action.values()) {
            assertThat(codes.add(action.code())).as("权限码重复: %s", action.code()).isTrue();
        }

        assertThat(codes).isEqualTo(expected);
        assertThat(Action.fromCode("production.run")).isEqualTo(Action.PRODUCTION_RUN);
        assertThatThrownBy(() -> Action.fromCode("admin")).isInstanceOf(IllegalArgumentException.class);
    }
}
