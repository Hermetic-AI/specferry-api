package io.specferry.core.model;

/**
 * IR 主版本。迁移用独立提交；不认识的新主版本只读（docs/01 §2）。
 */
public final class IrVersion {

    /** 当前写入使用的 IR 版本。 */
    public static final int CURRENT = 1;

    private IrVersion() {
    }

    /** 是否为可读写的已知版本。 */
    public static boolean isKnown(int version) {
        return version == CURRENT;
    }
}
