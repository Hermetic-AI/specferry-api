package io.specferry.apps.server.docs;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.SpecFerryProperties;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.doc.DocConflictException;
import io.specferry.core.model.doc.DocRelease;
import io.specferry.core.model.doc.DocReleaseState;
import io.specferry.core.model.doc.DocSite;
import io.specferry.core.model.doc.DocStore;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import io.specferry.tooling.docs.DocView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link DocBuildWorker} 的单元测试：DocStore / RevisionStore 用 Mockito mock，产物落
 * {@code @TempDir}。覆盖：无 DocStore 跳过、无可认领行空转、成功路径的暂存产物与清单、
 * 失败路径的 FAILED 回填（不中断调度）、来源根摘要不匹配拒绝构建、执行者/尝试次数透传。
 */
class DocBuildWorkerTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-16T08:00:00Z"), ZoneOffset.UTC);

    private static final String DOC_MARKDOWN = "# 使用说明\n\n正文内容。";
    private static final String DOC_TITLE = "接入指南";
    private static final String ORDER_KEY = "a100";
    private static final String TEST_WORKER_ID = "test-worker";

    @TempDir
    Path dataDir;

    @SuppressWarnings("unchecked")
    private ObjectProvider<DocStore> docStoreProviderOf(DocStore store) {
        ObjectProvider<DocStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        return provider;
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<RevisionStore> revisionStoreProviderOf(RevisionStore store) {
        ObjectProvider<RevisionStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(store);
        return provider;
    }

    private SpecFerryProperties properties() {
        return new SpecFerryProperties(dataDir.toString(), "", "", null);
    }

    @Test
    void missingDocStoreBeanSkipsPolling() {
        @SuppressWarnings("unchecked")
        ObjectProvider<DocStore> emptyProvider = mock(ObjectProvider.class);
        when(emptyProvider.getIfAvailable()).thenReturn(null);

        DocBuildWorker worker = new DocBuildWorker(emptyProvider, revisionStoreProviderOf(mock(RevisionStore.class)),
                properties(), new ObjectMapper(), FIXED_CLOCK);

        assertThat(worker.pollOnce()).isZero();
    }

    @Test
    void emptyQueueDoesNothing() {
        DocStore store = mock(DocStore.class);
        when(store.claimNext(any(), anyLong())).thenReturn(Optional.empty());

        DocBuildWorker worker = new DocBuildWorker(docStoreProviderOf(store),
                revisionStoreProviderOf(mock(RevisionStore.class)), properties(), new ObjectMapper(), FIXED_CLOCK);

        assertThat(worker.pollOnce()).isZero();
        verify(store, never()).finishBuild(any(), any(), anyBoolean(), any(), any(), anyInt());
    }

    @Test
    void buildWritesProductsManifestAndFinishesReady() throws IOException {
        DocStore store = mock(DocStore.class);
        RevisionStore revisionStore = mock(RevisionStore.class);
        DocRelease release = claimedRelease(null);
        DocSite site = new DocSite(release.siteId(), release.projectId(), "team-docs", "MEMBERS", null, 0L);
        when(store.claimNext(any(), anyLong())).thenReturn(Optional.of(release));
        when(store.findSite(release.siteId())).thenReturn(Optional.of(site));
        when(revisionStore.loadAtRevision(release.projectId(), release.lineId(), release.rev()))
                .thenReturn(List.of(document(release.lineId())));

        DocBuildWorker worker = new DocBuildWorker(docStoreProviderOf(store),
                revisionStoreProviderOf(revisionStore), properties(), new ObjectMapper(), FIXED_CLOCK);

        assertThat(worker.pollOnce()).isEqualTo(1);

        ArgumentCaptor<Sha256Digest> hash = ArgumentCaptor.forClass(Sha256Digest.class);
        ArgumentCaptor<ObjectId> artifact = ArgumentCaptor.forClass(ObjectId.class);
        verify(store).publishBuild(eq(release.releaseId()), hash.capture(), eq(TEST_WORKER_ID), eq(1),
                artifact.capture(), any());
        Path releaseDir = DocReleaseLayout.artifactDirectory(dataDir.toString(), release.releaseId(), artifact.getValue());
        byte[] docJson = Files.readAllBytes(releaseDir.resolve(DocReleaseLayout.FILE_DOC_JSON));
        DocView view = new ObjectMapper().readValue(docJson, DocView.class);
        assertThat(view.title()).isEqualTo("team-docs");
        assertThat(view.sourceRev()).isEqualTo("3");
        assertThat(view.generatedAtUtc()).isEqualTo("2026-12-16T08:00:00Z");
        assertThat(view.sections()).hasSize(1);
        assertThat(view.sections().get(0).title()).isEqualTo(DOC_TITLE);

        String indexHtml = Files.readString(releaseDir.resolve(DocReleaseLayout.FILE_INDEX_HTML),
                StandardCharsets.UTF_8);
        assertThat(indexHtml).startsWith("<!DOCTYPE html>").contains(DOC_TITLE);

        // manifest.json 存在且记录了产物文件清单（路径排序、逐文件 sha256）
        byte[] manifestBytes = Files.readAllBytes(releaseDir.resolve(DocReleaseLayout.FILE_MANIFEST_JSON));
        String manifest = new String(manifestBytes, StandardCharsets.UTF_8);
        assertThat(manifest).contains("{\"path\":\"doc.json\"");
        assertThat(manifest).contains("{\"path\":\"index.html\"");
        assertThat(manifest.indexOf("doc.json")).isLessThan(manifest.indexOf("index.html"));
        // 暂存目录已移动清理
        assertThat(DocReleaseLayout.stagingDirectory(dataDir.toString(), release.releaseId(), 1))
                .doesNotExist();
        // manifestHash = sha256(canonical manifest.json 字节)，回填携带 workerId/attempt
        assertThat(hash.getValue()).isEqualTo(Sha256Digest.of(manifestBytes));
    }

    @Test
    void buildFailureMarksReleaseFailedWithoutInterruptingPoll() throws IOException {
        DocStore store = mock(DocStore.class);
        RevisionStore revisionStore = mock(RevisionStore.class);
        DocRelease release = claimedRelease(null);
        when(store.claimNext(any(), anyLong())).thenReturn(Optional.of(release));
        when(store.findSite(any())).thenReturn(Optional.empty());
        when(revisionStore.loadAtRevision(any(), any(), anyLong()))
                .thenThrow(new IllegalStateException("RevisionStore 未装配（需要 MySQL 适配器提供 JdbcTemplate）"));

        DocBuildWorker worker = new DocBuildWorker(docStoreProviderOf(store),
                revisionStoreProviderOf(revisionStore), properties(), new ObjectMapper(), FIXED_CLOCK);

        assertThat(worker.pollOnce()).isEqualTo(1);

        verify(store).finishBuild(eq(release.releaseId()), isNull(), eq(false),
                eq("IllegalStateException: RevisionStore 未装配（需要 MySQL 适配器提供 JdbcTemplate）"),
                eq(TEST_WORKER_ID), eq(1));
        // 失败不产生产物目录，暂存目录也已清理
        assertThat(DocReleaseLayout.releaseDirectory(dataDir.toString(), release.releaseId())).doesNotExist();
        assertThat(DocReleaseLayout.stagingDirectory(dataDir.toString(), release.releaseId(), 1))
                .doesNotExist();
    }

    @Test
    void sourceRootMismatchFailsBeforeWritingProducts() {
        DocStore store = mock(DocStore.class);
        RevisionStore revisionStore = mock(RevisionStore.class);
        Sha256Digest expectedRoot = ObjectDigest.emptyRoot();
        Sha256Digest actualRoot = Sha256Digest.of("different".getBytes(StandardCharsets.UTF_8));
        DocRelease release = claimedRelease(expectedRoot);
        when(store.claimNext(any(), anyLong())).thenReturn(Optional.of(release));
        when(revisionStore.rootAtRevision(release.projectId(), release.lineId(), release.rev()))
                .thenReturn(Optional.of(actualRoot));

        DocBuildWorker worker = new DocBuildWorker(docStoreProviderOf(store),
                revisionStoreProviderOf(revisionStore), properties(), new ObjectMapper(), FIXED_CLOCK);

        assertThat(worker.pollOnce()).isEqualTo(1);
        verify(store).finishBuild(eq(release.releaseId()), isNull(), eq(false), any(),
                eq(TEST_WORKER_ID), eq(1));
        assertThat(DocReleaseLayout.releaseDirectory(dataDir.toString(), release.releaseId())).doesNotExist();
        verify(revisionStore, never()).loadAtRevision(any(), any(), anyLong());
    }

    @Test
    void failureRollbackOfFinishBuildIsSwallowed() {
        DocStore store = mock(DocStore.class);
        RevisionStore revisionStore = mock(RevisionStore.class);
        DocRelease release = claimedRelease(null);
        when(store.claimNext(any(), anyLong())).thenReturn(Optional.of(release));
        when(store.findSite(any())).thenThrow(new IllegalStateException("数据库不可用"));
        // 失败回填本身也失败：worker 不得把异常抛回调度器
        when(store.finishBuild(any(), any(), anyBoolean(), any(), any(), anyInt()))
                .thenThrow(new DocConflictException("发布不处于 BUILDING 状态"));

        DocBuildWorker worker = new DocBuildWorker(docStoreProviderOf(store),
                revisionStoreProviderOf(revisionStore), properties(), new ObjectMapper(), FIXED_CLOCK);

        assertThat(worker.pollOnce()).isEqualTo(1);
        verify(store).finishBuild(eq(release.releaseId()), isNull(), eq(false), any(),
                eq(TEST_WORKER_ID), eq(1));
    }

    @Test
    void tooManyObjectsFailsBeforeRendering() {
        DocStore store = mock(DocStore.class);
        RevisionStore revisionStore = mock(RevisionStore.class);
        DocRelease release = claimedRelease(null);
        when(store.claimNext(any(), anyLong())).thenReturn(Optional.of(release));
        when(store.findSite(any())).thenReturn(Optional.empty());
        // 两个参与对象，上限设为 1
        when(revisionStore.loadAtRevision(release.projectId(), release.lineId(), release.rev()))
                .thenReturn(List.of(document(release.lineId()), document(release.lineId())));

        DocBuildWorker worker = new DocBuildWorker(docStoreProviderOf(store),
                revisionStoreProviderOf(revisionStore), properties(), new ObjectMapper(), FIXED_CLOCK,
                3, 60, 60, 1, DocBuildWorker.DEFAULT_MAX_ARTIFACT_BYTES);

        assertThat(worker.pollOnce()).isEqualTo(1);

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(store).finishBuild(eq(release.releaseId()), isNull(), eq(false), message.capture(),
                eq(TEST_WORKER_ID), eq(1));
        assertThat(message.getValue()).contains("对象数量超过发布上限");
        // 未渲染、未落产物
        assertThat(DocReleaseLayout.releaseDirectory(dataDir.toString(), release.releaseId())).doesNotExist();
        assertThat(DocReleaseLayout.stagingDirectory(dataDir.toString(), release.releaseId(), 1)).doesNotExist();
    }

    @Test
    void oversizedArtifactsFailBeforePublishing() {
        DocStore store = mock(DocStore.class);
        RevisionStore revisionStore = mock(RevisionStore.class);
        DocRelease release = claimedRelease(null);
        when(store.claimNext(any(), anyLong())).thenReturn(Optional.of(release));
        when(store.findSite(any())).thenReturn(Optional.empty());
        when(revisionStore.loadAtRevision(release.projectId(), release.lineId(), release.rev()))
                .thenReturn(List.of(document(release.lineId())));

        // 产物字节上限设为 10 字节，正常渲染的 doc.json/index.html 必然超限
        DocBuildWorker worker = new DocBuildWorker(docStoreProviderOf(store),
                revisionStoreProviderOf(revisionStore), properties(), new ObjectMapper(), FIXED_CLOCK,
                3, 60, 60, DocBuildWorker.DEFAULT_MAX_OBJECTS, 10L);

        assertThat(worker.pollOnce()).isEqualTo(1);

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(store).finishBuild(eq(release.releaseId()), isNull(), eq(false), message.capture(),
                eq(TEST_WORKER_ID), eq(1));
        assertThat(message.getValue()).contains("发布产物字节数超过上限");
        assertThat(DocReleaseLayout.releaseDirectory(dataDir.toString(), release.releaseId())).doesNotExist();
        assertThat(DocReleaseLayout.stagingDirectory(dataDir.toString(), release.releaseId(), 1)).doesNotExist();
    }

    // ------------------------------------------------------------------
    // 固定数据
    // ------------------------------------------------------------------

    private DocRelease claimedRelease(Sha256Digest sourceRootHash) {
        ObjectId projectId = ObjectId.newId();
        ObjectId siteId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        return new DocRelease(ObjectId.newId(), siteId, projectId, lineId, 3L, "MEMBERS", "p0",
                null, DocReleaseState.BUILDING, null, ObjectId.newId(),
                sourceRootHash, 1L, 1, null, TEST_WORKER_ID, null);
    }

    /** 固定 revision 3 的 document 对象（payload 为纯 payload，与存储读模型同形）。 */
    private static StoredObject document(ObjectId lineId) {
        var payload = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        payload.put("title", DOC_TITLE);
        payload.put("body", DOC_MARKDOWN);
        return new StoredObject(ObjectId.newId(), ObjectKind.DOCUMENT, null, ORDER_KEY, payload);
    }
}
