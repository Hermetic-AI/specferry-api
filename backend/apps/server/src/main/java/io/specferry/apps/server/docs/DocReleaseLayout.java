package io.specferry.apps.server.docs;

import io.specferry.core.model.ObjectId;

import java.nio.file.Path;
import java.util.UUID;

/**
 * 发布产物的目录布局（docs/04 §4.1：{@code {dataDir}/releases/{releaseId}/build-{artifactId}/}）。
 *
 * <p>构建 worker 与站点内容读取共用同一布局与文件名；构建阶段先写入
 * {@code {dataDir}/tmp/{releaseId}/{attempt}/{artifactId}/} 暂存目录，完整校验后再原子移动到
 * {@code {dataDir}/releases/{releaseId}/build-{artifactId}/}。releaseId 解析为 UUID 后才作目录名，
 * 防路径穿越（ObjectId 契约已保证规范 UUID，此处冗余防御）。
 */
public final class DocReleaseLayout {

    /** 数据目录下的产物根目录名。 */
    public static final String RELEASES_DIR = "releases";

    /** 数据目录下的构建暂存根目录名。 */
    public static final String TMP_DIR = "tmp";

    /** 文档视图 JSON。 */
    public static final String FILE_DOC_JSON = "doc.json";

    /** 整页 HTML。 */
    public static final String FILE_INDEX_HTML = "index.html";

    /** 产物清单（canonical JSON，数组形如 {@code [{path, sha256}]）。 */
    public static final String FILE_MANIFEST_JSON = "manifest.json";

    private DocReleaseLayout() {
    }

    /** 发布根目录：{@code {dataDir}/releases/{releaseId}/}。 */
    public static Path releaseDirectory(String dataDir, ObjectId releaseId) {
        String dirName = UUID.fromString(releaseId.value()).toString();
        return Path.of(dataDir, RELEASES_DIR, dirName);
    }

    /** 旧版本的发布没有 artifactId，继续从原目录读取。 */
    public static Path artifactDirectory(String dataDir, ObjectId releaseId, ObjectId artifactId) {
        Path base = releaseDirectory(dataDir, releaseId);
        return artifactId == null ? base : base.resolve("build-" + artifactId.value());
    }

    /** 本次尝试的暂存根目录：{@code {dataDir}/tmp/{releaseId}/{attempt}/}。 */
    public static Path stagingDirectory(String dataDir, ObjectId releaseId, int attempt) {
        String dirName = UUID.fromString(releaseId.value()).toString();
        if (attempt <= 0) {
            throw new IllegalArgumentException("attempt 必须为正数: " + attempt);
        }
        return Path.of(dataDir, TMP_DIR, dirName, String.valueOf(attempt));
    }
}
