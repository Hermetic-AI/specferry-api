package io.specferry.core.model.doc;

/**
 * 文档发布域的乐观并发冲突（docs/03 §4.2：CAS 不匹配、唯一键冲突或状态机不满足）。
 *
 * <p>{@link DocStore} 契约声明抛 {@link IllegalStateException}，本类是其语义子类：建站点唯一键
 * 冲突、建发布的 {@code lock_version} CAS 不匹配、回滚目标非 READY 等都归入此处，HTTP 层统一
 * 映射为 409。保持继承关系是为了让按 {@code IllegalStateException} 断言的调用方（含既有契约
 * 用例）不受影响。
 */
public class DocConflictException extends IllegalStateException {

    public DocConflictException(String message) {
        super(message);
    }
}
