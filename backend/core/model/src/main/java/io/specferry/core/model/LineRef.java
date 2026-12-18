package io.specferry.core.model;

import java.util.Objects;

/**
 * 协作线引用。{@code project_line} 以 (project_id, line_id) 为主键，同项目按 line 串行分配 revision；
 * P0 每个项目只有一条 main 线（docs/01 §4）。
 */
public record LineRef(ObjectId projectId, ObjectId lineId) {

    public LineRef {
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(lineId, "lineId must not be null");
    }
}
