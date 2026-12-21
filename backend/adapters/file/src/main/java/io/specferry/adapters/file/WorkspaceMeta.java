package io.specferry.adapters.file;

import io.specferry.core.model.ObjectId;
import java.util.Objects;

/**
 * 工作区元数据（docs/01 §3「Git 目录约定」）。
 *
 * <p>按存放位置拆成两半：{@code projectId} 写在工作区根的 {@code specferry.yaml}
 * （可提交、跨机器共享）；{@code lineId/ref/subdir} 写在 {@code .specferry/local/workspace.json}
 * （本机绑定游标，gitignore 忽略，docs/01 §3「.specferry/local/ 全部忽略」）。
 *
 * @param projectId 项目 ID，位于 specferry.yaml；不得为 null
 * @param lineId    协作线 ID（P0 每项目只有 main），位于 .specferry/local/workspace.json；可为 null
 * @param ref       绑定的 Git ref（如 {@code main}），位于 .specferry/local/workspace.json；可为 null
 * @param subdir    工作区相对仓库根的子目录（如 {@code orders}），位于 .specferry/local/workspace.json；
 *                  可为 null 表示仓库根
 */
public record WorkspaceMeta(ObjectId projectId, ObjectId lineId, String ref, String subdir) {

    public WorkspaceMeta {
        Objects.requireNonNull(projectId, "projectId must not be null");
    }
}
