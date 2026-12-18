package io.specferry.core.model.doc;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 文档发布域模型的构造校验（docs/03 §4.2）：非空字段缺失即抛 {@code NullPointerException}，
 * 负数版本/revision 拒绝；冲突异常保持 {@code IllegalStateException} 语义（契约口径）。
 */
class DocModelTest {

    @Test
    void docSiteRejectsMissingFields() {
        ObjectId id = ObjectId.newId();
        assertThatNullPointerException().isThrownBy(() -> new DocSite(null, id, "s", "MEMBERS", null, 0L));
        assertThatNullPointerException().isThrownBy(() -> new DocSite(id, null, "s", "MEMBERS", null, 0L));
        assertThatNullPointerException().isThrownBy(() -> new DocSite(id, id, null, "MEMBERS", null, 0L));
        assertThatNullPointerException().isThrownBy(() -> new DocSite(id, id, "s", null, null, 0L));
    }

    @Test
    void docSiteRejectsNegativeLockVersion() {
        ObjectId id = ObjectId.newId();
        assertThatThrownBy(() -> new DocSite(id, id, "s", "MEMBERS", null, -1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lockVersion");
    }

    @Test
    void docSiteAllowsNullCurrentRelease() {
        ObjectId id = ObjectId.newId();
        DocSite site = new DocSite(id, id, "s", "MEMBERS", null, 0L);
        assertThat(site.currentReleaseId()).isNull();
        assertThat(site.lockVersion()).isZero();
    }

    @Test
    void docReleaseRejectsMissingFields() {
        ObjectId id = ObjectId.newId();
        Sha256Digest digest = Sha256Digest.of(new byte[Sha256Digest.LENGTH]);
        assertThatNullPointerException().isThrownBy(
                () -> new DocRelease(null, id, id, id, 1L, "MEMBERS", "p0", digest, DocReleaseState.QUEUED,
                        null, id));
        assertThatNullPointerException().isThrownBy(
                () -> new DocRelease(id, id, id, id, 1L, null, "p0", digest, DocReleaseState.QUEUED, null, id));
        assertThatNullPointerException().isThrownBy(
                () -> new DocRelease(id, id, id, id, 1L, "MEMBERS", null, digest, DocReleaseState.QUEUED,
                        null, id));
        assertThatNullPointerException().isThrownBy(
                () -> new DocRelease(id, id, id, id, 1L, "MEMBERS", "p0", digest, null, null, id));
    }

    @Test
    void docReleaseRejectsNegativeRev() {
        ObjectId id = ObjectId.newId();
        assertThatThrownBy(() -> new DocRelease(id, id, id, id, -1L, "MEMBERS", "p0", null,
                DocReleaseState.QUEUED, null, id))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rev");
    }

    @Test
    void docConflictExceptionKeepsIllegalStateSemantics() {
        assertThat(new DocConflictException("lock_version 不匹配"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("lock_version 不匹配");
    }
}
