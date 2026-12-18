package io.specferry.core.policy;

import io.specferry.core.model.ObjectId;

import java.util.Objects;

/**
 * 被访问的资源。服务端从资源 ID 回查项目和空间，再核对 URL 所属关系；无权知道存在性的资源统一返回 404（docs/04 §2.2）。
 *
 * <p>资源类型为受控清单的项目资源名（project、site、release、binding、IR 对象种类等），
 * 与 {@code resource(workspace_id, project_id, type, id, parent_id, classification)} 对应。
 *
 * @param type           资源类型
 * @param id             资源 ID
 * @param projectId      所属项目；空间级资源为 null
 * @param workspaceId    所属空间
 * @param parentId       父目录 ID；用于匹配祖先目录规则
 * @param classification 敏感级别，未分级为 null
 */
public record ResourceRef(
        String type,
        ObjectId id,
        ObjectId projectId,
        ObjectId workspaceId,
        ObjectId parentId,
        String classification) {

    public ResourceRef {
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(workspaceId, "workspaceId must not be null");
    }
}
