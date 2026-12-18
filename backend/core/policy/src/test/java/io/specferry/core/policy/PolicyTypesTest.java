package io.specferry.core.policy;

import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PolicyTypesTest {

    @Test
    void secretsNeverLeakThroughToString() {
        LoginContext login = new LoginContext(IdentityProvider.LOCAL_ISSUER, "alice", "s3cret".toCharArray());

        assertThat(login.toString()).doesNotContain("s3cret").contains("****");
        assertThat(login.credential()).containsExactly("s3cret".toCharArray());

        login.destroy();
        assertThat(login.credential()).containsOnly('\0');
    }

    @Test
    void secretLeaseIsWipedOnClose() {
        SecretLease lease = new SecretLease(new byte[] {1, 2, 3}, Instant.MAX);

        assertThat(lease.value()).containsExactly(1, 2, 3);
        assertThat(lease.toString()).doesNotContain("1, 2, 3");

        lease.close();
        assertThat(lease.value()).containsOnly(0);
    }

    @Test
    void secretRefParsesAndRendersAliasForm() {
        SecretRef ref = SecretRef.parse("secret:order-read");

        assertThat(ref.name()).isEqualTo("order-read");
        assertThat(ref.ref()).isEqualTo("secret:order-read");
        assertThatThrownBy(() -> SecretRef.parse("order-read")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SecretRef.parse("secret:")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void policyContextIsImmutable() {
        Map<String, String> source = new HashMap<>(Map.of("environment", "protected"));

        PolicyContext context = new PolicyContext(7, source);
        source.put("environment", "normal");

        assertThat(context.attributes()).containsEntry("environment", "protected");
        assertThatThrownBy(() -> context.attributes().put("x", "y"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void decisionDistinguishesAllowFromDefaultDeny() {
        assertThat(Decision.allow("ROLE_GRANTED").isAllowed()).isTrue();
        assertThat(Decision.deny(Decision.DEFAULT_DENY).isAllowed()).isFalse();
        assertThatThrownBy(() -> Decision.deny(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void directoryPageStopsAtNullCursor() {
        DirectoryPage page = new DirectoryPage(null, List.of(new DirectoryChange(
                DirectoryChange.Type.UPSERT, "u-1", "user", null, Map.of())));

        assertThat(page.hasMore()).isFalse();
        assertThatThrownBy(() -> page.changes().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void principalAndResourceRequireIdentity() {
        ObjectId id = ObjectId.newId();

        assertThat(PrincipalRef.user(id).type()).isEqualTo(SubjectType.USER);
        assertThat(PrincipalRef.serviceAccount(id).type().code()).isEqualTo("service_account");
        assertThatThrownBy(() -> new ResourceRef("project", id, null, null, null, null))
                .isInstanceOf(NullPointerException.class);
    }
}
