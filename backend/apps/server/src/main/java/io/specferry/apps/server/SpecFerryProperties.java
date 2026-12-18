package io.specferry.apps.server;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * 服务端运行参数，前缀 {@code specferry}。环境变量按宽松绑定对应，如 {@code SPECFERRY_DATA_DIR}。
 *
 * @param dataDir   数据目录：blobs、releases、tmp（docs/04 §4.1）
 * @param publicUrl 工作台对外地址，未配置为空串
 * @param docsUrl   文档站点对外地址，未配置为空串；站点域与工作台域分离
 * @param crypto    密钥配置
 * @param limits    资源限额（P1-07），未配置时全部取默认值
 */
@ConfigurationProperties("specferry")
public record SpecFerryProperties(String dataDir, String publicUrl, String docsUrl, Crypto crypto, Limits limits) {

    private static final String DEFAULT_DATA_DIR = "./data";

    // 存在兼容旧 4 参构造，显式标注规范构造为绑定入口（Spring Boot 多构造函数时不再自动推断）
    @ConstructorBinding
    public SpecFerryProperties {
        if (dataDir == null || dataDir.isBlank()) {
            dataDir = DEFAULT_DATA_DIR;
        }
        if (publicUrl == null) {
            publicUrl = "";
        }
        if (docsUrl == null) {
            docsUrl = "";
        }
        crypto = crypto == null ? new Crypto(null) : crypto;
        limits = limits == null ? Limits.defaults() : limits;
    }

    /** 兼容旧 4 参构造（测试直接构造）：限额使用默认值。 */
    public SpecFerryProperties(String dataDir, String publicUrl, String docsUrl, Crypto crypto) {
        this(dataDir, publicUrl, docsUrl, crypto, null);
    }

    /**
     * @param masterKey 信封加密主密钥的 Base64 文本（32 字节随机数），主密钥独立挂载、不落配置文件
     */
    public record Crypto(String masterKey) {

        public boolean isConfigured() {
            return masterKey != null && !masterKey.isBlank();
        }
    }

    /**
     * 资源限额（P1-07）：防止超大请求、超多操作与超大对象拖垮服务。
     *
     * <p>所有字段在构造时归一化：{@code null} 或非正数一律回落默认值，保证调用方无需再判空。
     *
     * @param maxImportBytes     单次 OpenAPI 导入/预览文档字节上限，默认 10 MiB（10485760）
     * @param maxChanges         单次变更提交的操作条数上限，默认 2000
     * @param maxObjectBytes     单个对象序列化后的字节数上限，默认 1 MiB（1048576）
     * @param maxSnapshotObjects 快照/导入解析对象总数上限，默认 10000
     * @param maxPageSize        分页接口 {@code size} 上限，默认 100
     */
    public record Limits(
            Long maxImportBytes,
            Integer maxChanges,
            Long maxObjectBytes,
            Integer maxSnapshotObjects,
            Integer maxPageSize) {

        public static final long DEFAULT_MAX_IMPORT_BYTES = 10L * 1024 * 1024;
        public static final int DEFAULT_MAX_CHANGES = 2000;
        public static final long DEFAULT_MAX_OBJECT_BYTES = 1024L * 1024;
        public static final int DEFAULT_MAX_SNAPSHOT_OBJECTS = 10_000;
        public static final int DEFAULT_MAX_PAGE_SIZE = 100;

        public Limits {
            maxImportBytes = positiveOr(maxImportBytes, DEFAULT_MAX_IMPORT_BYTES);
            maxChanges = positiveOr(maxChanges, DEFAULT_MAX_CHANGES);
            maxObjectBytes = positiveOr(maxObjectBytes, DEFAULT_MAX_OBJECT_BYTES);
            maxSnapshotObjects = positiveOr(maxSnapshotObjects, DEFAULT_MAX_SNAPSHOT_OBJECTS);
            maxPageSize = positiveOr(maxPageSize, DEFAULT_MAX_PAGE_SIZE);
        }

        /** 全部取默认值的限额。 */
        public static Limits defaults() {
            return new Limits(null, null, null, null, null);
        }

        private static long positiveOr(Long value, long fallback) {
            return value == null || value <= 0 ? fallback : value;
        }

        private static int positiveOr(Integer value, int fallback) {
            return value == null || value <= 0 ? fallback : value;
        }
    }
}
