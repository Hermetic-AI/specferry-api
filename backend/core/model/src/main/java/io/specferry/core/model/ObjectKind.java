package io.specferry.core.model;

import java.util.Arrays;

/**
 * 对象种类。枚举名即写入 YAML 与 {@code object_head.kind} 的编码（docs/01 §2）。
 */
public enum ObjectKind {

    /** 目录：name、继承的 authRef、headers、hooks；禁止成环。 */
    FOLDER,
    /** 接口：protocol 为判别字段，contract / manual / execution / provenance / extensions。 */
    OPERATION,
    /** 模型：内部使用 JSON Schema 2020-12 可表达子集，保留原始方言。 */
    SCHEMA,
    /** 环境：变量声明、非敏感默认值与 secretRef；不包含密钥。 */
    ENVIRONMENT,
    /** 示例：脱敏输入输出，与真实运行历史分离。 */
    EXAMPLE,
    TEST,
    SCENARIO,
    /** 文档：标题与 UTF-8 Markdown 正文。 */
    DOCUMENT,
    /** 附件：按内容摘要存储。 */
    ASSET,
    /** 项目级可同步默认值，作为单例纳入对象清单与摘要，物理上写入 specferry.yaml。 */
    SETTINGS;

    /** 与文件格式一致的编码。 */
    public String code() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }

    public static ObjectKind fromCode(String code) {
        return Arrays.stream(values())
                .filter(kind -> kind.code().equals(code))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未知的对象种类: " + code));
    }
}
