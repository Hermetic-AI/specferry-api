package io.specferry.apps.server.api;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * API 契约自动化门禁（B19）：读取仓库内 {@code docs/api/openapi.yaml} 与 {@code docs/api/error-codes.md}，
 * 断言 OpenAPI 3.x 结构、关键端点齐全、每个 path 至少有一个 HTTP 操作、核心 schema（ApiError 等）存在，
 * 且错误码表覆盖当前代码真实存在的稳定错误码。普通 JUnit，不依赖 MySQL 与 Spring 容器。
 */
class OpenApiContractTest {

    /** 关键端点（B08/B14/B19 验收清单）。 */
    private static final List<String> REQUIRED_PATHS = List.of(
            "/api/v1/auth/login",
            "/api/v1/projects",
            "/api/v1/projects/{projectId}/lines/{lineId}/changes",
            "/api/v1/projects/{projectId}/lines/{lineId}/import/openapi",
            "/api/v1/projects/{projectId}/lines/{lineId}/export/openapi",
            "/api/v1/sync/plan",
            "/api/v1/projects/{projectId}/sites",
            "/api/v1/sites/{siteId}/releases",
            "/api/v1/sites/{siteId}/content",
            "/api/v1/sites/{siteId}/index.html",
            "/api/v1/projects/{projectId}/members",
            "/api/v1/audits",
            "/api/v1/projects/{projectId}/outbox");

    /** 文档必须声明的核心 schema（ApiError 为统一错误体契约）。 */
    private static final List<String> REQUIRED_SCHEMAS = List.of("ApiError", "FieldError", "MeResponse");

    /** 错误码表中必须存在的稳定错误码（与 ApiError.java 常量对齐）。 */
    private static final List<String> REQUIRED_ERROR_CODES = List.of(
            "UNAUTHENTICATED",
            "FORBIDDEN",
            "NOT_FOUND",
            "METHOD_NOT_ALLOWED",
            "VALIDATION_FAILED",
            "MALFORMED_REQUEST",
            "INTERNAL_ERROR",
            "EXPECTED_REV_MISMATCH",
            "OBJECT_DIGEST_MISMATCH",
            "IDEM_KEY_CONFLICT",
            "OBJECT_NOT_FOUND",
            "BASE_EXPIRED",
            "BOOTSTRAP_ALREADY_DONE",
            "TOO_MANY_ATTEMPTS",
            "RELEASE_NOT_READY",
            "DOC_CONFLICT",
            "PROJECT_CONFLICT",
            "LINE_CONFLICT",
            "PROJECT_ARCHIVED",
            "LINE_ARCHIVED",
            "LAST_ADMIN_PROTECTED",
            "SNAPSHOT_TOO_LARGE",
            "OUTBOX_CONFLICT",
            "LOGIN_PROVIDER_CONFLICT",
            "PAYLOAD_TOO_LARGE");

    private static final Set<String> HTTP_METHODS = Set.of("get", "post", "put", "patch", "delete");

    @Test
    @SuppressWarnings("unchecked")
    void openApiDocumentDeclaresCoreEndpointsSchemasAndErrorCodes() throws IOException {
        Path docsDir = locateDocsApiDir();
        Path openApiFile = docsDir.resolve("openapi.yaml");
        Path errorCodesFile = docsDir.resolve("error-codes.md");
        assertThat(openApiFile).as("应存在 docs/api/openapi.yaml").isRegularFile();
        assertThat(errorCodesFile).as("应存在 docs/api/error-codes.md").isRegularFile();

        Map<String, Object> root;
        try (Reader reader = Files.newBufferedReader(openApiFile, StandardCharsets.UTF_8)) {
            Object loaded = new Yaml().load(reader);
            assertThat(loaded).as("openapi.yaml 应解析为映射").isInstanceOf(Map.class);
            root = (Map<String, Object>) loaded;
        }

        // OpenAPI 3.x 顶层版本
        Object openapiVersion = root.get("openapi");
        assertThat(openapiVersion).as("openapi 字段应存在").isInstanceOf(String.class);
        assertThat((String) openapiVersion).matches("3\\.\\d+(\\.\\d+)?");

        // paths：关键端点齐全，且每个 path 至少声明一个 HTTP 操作
        Object pathsNode = root.get("paths");
        assertThat(pathsNode).as("paths 应为映射").isInstanceOf(Map.class);
        Map<String, Object> paths = (Map<String, Object>) pathsNode;
        assertThat(paths).as("paths 不应为空").isNotEmpty();
        assertThat(paths.keySet()).as("paths 应包含关键端点").containsAll(REQUIRED_PATHS);
        for (Map.Entry<String, Object> entry : paths.entrySet()) {
            String path = entry.getKey();
            assertThat(entry.getValue()).as("path %s 的节点应为映射", path).isInstanceOf(Map.class);
            Map<String, Object> pathItem = (Map<String, Object>) entry.getValue();
            boolean hasOperation = pathItem.keySet().stream().anyMatch(HTTP_METHODS::contains);
            assertThat(hasOperation)
                    .as("path %s 至少应声明一个 get/post/put/patch/delete 操作", path).isTrue();
        }

        // components.schemas：统一错误体等核心 schema 必须存在
        Object componentsNode = root.get("components");
        assertThat(componentsNode).as("components 应为映射").isInstanceOf(Map.class);
        Map<String, Object> components = (Map<String, Object>) componentsNode;
        Object schemasNode = components.get("schemas");
        assertThat(schemasNode).as("components.schemas 应为映射").isInstanceOf(Map.class);
        Map<String, Object> schemas = (Map<String, Object>) schemasNode;
        assertThat(schemas.keySet()).as("components.schemas 应包含核心 schema")
                .containsAll(REQUIRED_SCHEMAS);
        for (String schemaName : REQUIRED_SCHEMAS) {
            assertThat(schemas.get(schemaName)).as("schema %s 应非空", schemaName)
                    .isInstanceOf(Map.class);
            assertThat((Map<String, Object>) schemas.get(schemaName)).isNotEmpty();
        }

        // 错误码表：覆盖当前真实错误码
        String errorCodes = Files.readString(errorCodesFile, StandardCharsets.UTF_8);
        Set<String> missingCodes = new LinkedHashSet<>();
        for (String code : REQUIRED_ERROR_CODES) {
            if (!errorCodes.contains(code)) {
                missingCodes.add(code);
            }
        }
        assertThat(missingCodes).as("docs/api/error-codes.md 缺少错误码：%s", missingCodes).isEmpty();
    }

    /** 从模块工作目录向上定位仓库内 docs/api（优先当前目录，兼容 Gradle 模块/仓库根工作目录）。 */
    private static Path locateDocsApiDir() {
        String userDir = System.getProperty("user.dir");
        if (userDir == null || userDir.isBlank()) {
            fail("无法定位 docs/api：user.dir 为空");
        }
        Path current = Paths.get(userDir).toAbsolutePath().normalize();
        for (int depth = 0; depth <= 6 && current != null; depth++) {
            Path candidate = current.resolve("docs").resolve("api");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        fail("无法定位 docs/api（从 user.dir=" + userDir + " 向上 6 级未找到 docs/api 目录）");
        return null;
    }
}
