package io.specferry.core.model.revision;

/** 锁定水位后发现提交目标已归档。 */
public final class ArchivedWriteException extends RuntimeException {
    public enum Target { PROJECT, LINE }

    private final Target target;

    public ArchivedWriteException(Target target) {
        super(target == Target.PROJECT ? "项目已归档，不允许写入" : "协作线已归档，不允许写入");
        this.target = target;
    }

    public Target target() {
        return target;
    }
}
