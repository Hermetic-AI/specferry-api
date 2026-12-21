package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.SpecFerryProperties;
import io.specferry.apps.server.api.dto.DocReleasePageResponse;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.doc.DocRelease;
import io.specferry.core.model.doc.DocReleaseState;
import io.specferry.core.model.doc.DocSite;
import io.specferry.core.model.doc.DocStore;
import io.specferry.core.model.revision.RevisionStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link DocServiceImpl#listReleases} 分页单元测试（P1-07）：页码/页大小边界、越界页、size 收敛到
 * 服务端上限，以及非法参数拒绝。
 */
class DocReleasePaginationTest {

    private static final ObjectId PROJECT_ID = ObjectId.newId();
    private static final ObjectId LINE_ID = ObjectId.newId();
    private static final ObjectId SITE_ID = ObjectId.newId();
    private static final ObjectId USER_ID = ObjectId.newId();
    private static final String PRINCIPAL = "alice";

    private final DocStore docStore = mock(DocStore.class);
    private final UserDirectory userDirectory = mock(UserDirectory.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<ProjectAccessGuard> guardProvider = mock(ObjectProvider.class);

    private DocServiceImpl service;

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    @BeforeEach
    void setUp() {
        SpecFerryProperties properties = new SpecFerryProperties("./data", "", "", null,
                new SpecFerryProperties.Limits(10_000L, 2000, 1_000_000L, 10_000, 3));
        service = new DocServiceImpl(provider(docStore), provider(userDirectory), guardProvider, properties);
        when(userDirectory.requireByUsername(PRINCIPAL))
                .thenReturn(new UserDirectory.UserRecord(USER_ID, "Alice", false));
        DocSite site = new DocSite(SITE_ID, PROJECT_ID, "team-docs", "MEMBERS", null, 2);
        when(docStore.findSite(SITE_ID)).thenReturn(Optional.of(site));
        List<DocRelease> releases = IntStream.rangeClosed(1, 5)
                .mapToObj(i -> new DocRelease(ObjectId.newId(), SITE_ID, PROJECT_ID, LINE_ID, i, "MEMBERS",
                        "p0", null, DocReleaseState.READY, null, USER_ID))
                .toList();
        when(docStore.listReleases(SITE_ID)).thenReturn(releases);
    }

    @Test
    void firstPageReturnsRequestedSliceAndTotal() {
        DocReleasePageResponse page = service.listReleases(SITE_ID.value(), 0, 2, PRINCIPAL);

        assertThat(page.page()).isZero();
        assertThat(page.size()).isEqualTo(2);
        assertThat(page.total()).isEqualTo(5L);
        assertThat(page.items()).hasSize(2);
        assertThat(page.items().get(0).rev()).isEqualTo(1L);
        assertThat(page.items().get(1).rev()).isEqualTo(2L);
    }

    @Test
    void lastPartialPageReturnsRemainingItems() {
        DocReleasePageResponse page = service.listReleases(SITE_ID.value(), 2, 2, PRINCIPAL);

        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).rev()).isEqualTo(5L);
        assertThat(page.total()).isEqualTo(5L);
    }

    @Test
    void pageBeyondEndReturnsEmptyItemsWithTotal() {
        DocReleasePageResponse page = service.listReleases(SITE_ID.value(), 5, 2, PRINCIPAL);

        assertThat(page.items()).isEmpty();
        assertThat(page.total()).isEqualTo(5L);
        assertThat(page.page()).isEqualTo(5);
    }

    @Test
    void sizeAboveServerMaximumIsClamped() {
        DocReleasePageResponse page = service.listReleases(SITE_ID.value(), 0, 10, PRINCIPAL);

        assertThat(page.size()).isEqualTo(3);
        assertThat(page.items()).hasSize(3);
        assertThat(page.total()).isEqualTo(5L);
    }

    @Test
    void negativePageOrNonPositiveSizeIsRejected() {
        assertThatThrownBy(() -> service.listReleases(SITE_ID.value(), -1, 20, PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("page"));
        assertThatThrownBy(() -> service.listReleases(SITE_ID.value(), 0, 0, PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("size"));
    }
}
