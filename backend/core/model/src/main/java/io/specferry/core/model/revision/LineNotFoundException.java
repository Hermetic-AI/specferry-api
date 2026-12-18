package io.specferry.core.model.revision;

import io.specferry.core.model.ObjectId;

/**
 * 协作线不存在。
 *
 * <p>多协作线约束下，只有项目尚无任何协作线时才允许首次写入自动创建 main 线；其它未知线
 * 一律拒绝，不再静默建分支。API 层据此映射为 404/422（由 GlobalExceptionHandler 统一处理）。
 */
public class LineNotFoundException extends RuntimeException {

    private final ObjectId projectId;
    private final ObjectId lineId;

    public LineNotFoundException(ObjectId projectId, ObjectId lineId) {
        super("协作线不存在: " + lineId.value());
        this.projectId = projectId;
        this.lineId = lineId;
    }

    public ObjectId projectId() {
        return projectId;
    }

    public ObjectId lineId() {
        return lineId;
    }
}
