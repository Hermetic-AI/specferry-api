package io.specferry.core.model.revision;

import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 版本存储端口（docs/00 §4）。实现方保证 {@link #apply} 在单个事务内完成水位校验、
 * 幂等判定、版本写入与根摘要重算，任一失败全部回滚；数据库事务不得延伸到 Git 等外部操作。
 */
public interface RevisionStore {

    /** 协作线当前水位；从未有过提交时为空。 */
    Optional<LineHead> head(ObjectId projectId, ObjectId lineId);

    /**
     * 查询协作线是否存在并返回当前水位（语义同 {@link #head}）。
     *
     * @param projectId 项目
     * @param lineId    协作线
     * @return 协作线水位；不存在时为空
     */
    default Optional<LineHead> findLine(ObjectId projectId, ObjectId lineId) {
        return head(projectId, lineId);
    }

    /**
     * 显式创建协作线（head_rev=0，根摘要为空线根）。
     *
     * <p>同项目同名冲突或协作线 ID 已存在时抛 {@link IllegalArgumentException}（由 API 层映射
     * 为 409/422）。
     *
     * @param projectId 项目
     * @param lineId    协作线 ID
     * @param name      协作线名称（同项目内唯一）
     */
    default void createLine(ObjectId projectId, ObjectId lineId, String name) {
        throw new UnsupportedOperationException("当前 RevisionStore 实现不支持显式创建协作线");
    }

    /**
     * 按 (项目, 线, 主体, 幂等键) 查找历史提交或幂等回执。
     *
     * <p>有版本写入时来自 {@code change_set}，无效果操作的回执来自 {@code idempotency_receipt}；
     * 返回原 rev、原请求摘要与原根摘要。
     */
    Optional<ReplayedChange> findByIdemKey(ObjectId projectId, ObjectId lineId, ObjectId actorId, UUID idemKey);

    /**
     * 读取指定 revision 的根摘要。
     *
     * <p>rev=0 固定返回空线根摘要；rev&gt;0 查询 {@code change_set(project, line, rev).root_hash}，
     * 该 revision 不存在时返回空。供发布前校验与历史快照核对使用。
     *
     * @param projectId 项目
     * @param lineId    协作线
     * @param rev       目标 revision
     * @return 根摘要；历史 revision 不存在时为空
     */
    default Optional<Sha256Digest> rootAtRevision(ObjectId projectId, ObjectId lineId, long rev) {
        return rev == 0 ? Optional.of(ObjectDigest.emptyRoot()) : Optional.empty();
    }

    /**
     * 读取协作线的全部活动对象（不含已删除），按 orderKey 升序。
     *
     * <p>每个对象取 {@code object_head} 指向版本的 payload；空线返回空列表。供导出等
     * 快照读取场景使用，与 {@link #apply} 的写入路径无关。
     *
     * @param projectId 项目
     * @param lineId    协作线
     * @return 全部活动对象；排序稳定，不含墓碑对象
     */
    List<StoredObject> loadAll(ObjectId projectId, ObjectId lineId);

    /**
     * 按对象 ID 批量读取当前活动对象（P2-07：字段权限/增量校验只读取本次涉及对象）。
     * 默认实现基于 {@link #loadAll} 过滤，JDBC 实现下推为 IN 查询。
     */
    default List<StoredObject> loadByIds(ObjectId projectId, ObjectId lineId, Set<ObjectId> objectIds) {
        if (objectIds == null || objectIds.isEmpty()) {
            return List.of();
        }
        return loadAll(projectId, lineId).stream().filter(o -> objectIds.contains(o.id())).toList();
    }

    /** 按类型读取当前活动对象（用于 settings 单例校验）。 */
    default List<StoredObject> loadByKind(ObjectId projectId, ObjectId lineId, ObjectKind kind) {
        return loadAll(projectId, lineId).stream().filter(o -> o.kind() == kind).toList();
    }

    /** 读取指定父目录的直接子对象（用于删除目录引用校验）。 */
    default List<StoredObject> loadChildren(ObjectId projectId, ObjectId lineId, Set<ObjectId> parentIds) {
        if (parentIds == null || parentIds.isEmpty()) {
            return List.of();
        }
        return loadAll(projectId, lineId).stream()
                .filter(o -> o.parentId() != null && parentIds.contains(o.parentId())).toList();
    }

    /**
     * 读取协作线在固定 revision R 的对象现行版本（docs/01 §4「读取 revision R」），按 orderKey 升序。
     *
     * <p>每个对象取 {@code rev ≤ R} 的最新版本；该版本是墓碑（删除）或对象在 R 之后才创建时，
     * 对象不出现。返回的 {@link StoredObject#payload()} 为该版本纯 payload，排序与 {@link #loadAll}
     * 同口径。供文档发布等「固定 revision 渲染」场景使用（docs/03 §4.1），与写入路径无关。
     *
     * @param projectId 项目
     * @param lineId    协作线
     * @param rev       固定 revision（含）
     * @return 该 revision 的活动对象；排序稳定，不含墓碑对象
     */
    List<StoredObject> loadAtRevision(ObjectId projectId, ObjectId lineId, long rev);

    /** 固定版本分页，同一排序键下以对象 ID 升序。 */
    default List<StoredObject> loadPageAtRevision(ObjectId projectId, ObjectId lineId, long rev,
            int offset, long limit) {
        return loadAtRevision(projectId, lineId, rev).stream().skip(offset).limit(limit).toList();
    }

    /**
     * 原子应用一次变更。
     *
     * @throws RevisionConflict 水位不一致、摘要前置条件不满足、目标不存在或幂等键冲突
     * @throws LineNotFoundException 协作线不存在且项目已有多条协作线（不再静默创建）
     */
    ChangeResult apply(ChangeCommand command);
}
