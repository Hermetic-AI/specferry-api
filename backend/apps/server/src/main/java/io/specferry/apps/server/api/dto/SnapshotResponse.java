package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * 协作线固定版本快照。
 *
 * @param projectId 项目 ID
 * @param lineId    协作线 ID
 * @param rev       快照 revision；空线未指定 rev 时为 0
 * @param rootHash  该 revision 的根摘要（64 位十六进制）
 * @param objects   该 revision 的活动对象（不含墓碑），按 orderKey 升序；每项含摘要与完整扁平 IR 对象
 */
public record SnapshotResponse(
        String projectId, String lineId, long rev, String rootHash, List<SnapshotObject> objects) {

    public SnapshotResponse {
        objects = objects == null ? List.of() : List.copyOf(objects);
    }
}
